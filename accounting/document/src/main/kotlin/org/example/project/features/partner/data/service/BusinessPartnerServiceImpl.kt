package org.example.project.features.partner.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.core.domain.dto.partner.BusinessPartnerDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.partner.domain.mapper.toDto
import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.partner.domain.models.PartnerRoleFlags
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.partner.domain.service.BusinessPartnerService
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.infrastructure.errors.PosException
import org.slf4j.MDC
import java.util.UUID

/**
 * See [BusinessPartnerService]. Every method runs in one [Transactor.run]; the repositories open none and
 * the mapper runs no query. Role flags and IBANs are read batched for all parties of a response.
 *
 * **The merge's statement order is kept** (slice 2 Decision 12): all reads, then all refusals, then the writes —
 * the debtor role re-pointed first, then the creditor role and the IBANs, then the merge pointer. Every write is
 * shared SQL, so the merge joins a caller's open transaction and a read after it sees the merged state.
 */
class BusinessPartnerServiceImpl(
    private val partners: BusinessPartnerRepository,
    private val suppliers: SupplierRepository,
    private val debtors: DebtorRepository,
    private val employees: EmployeeRepository,
    private val auditService: TransactionAuditService,
    private val tx: Transactor,
) : BusinessPartnerService {
    override suspend fun duplicates(limit: Int): BusinessPartnerDto.DuplicateListResponseDto =
        tx.run {
            val groups = partners.findDuplicateGroups(limit)
            val dtos = toDtos(groups.flatMap { it.partners })
            BusinessPartnerDto.DuplicateListResponseDto(
                groups =
                    groups.map { group ->
                        BusinessPartnerDto.DuplicateGroupDto(
                            key = group.key,
                            partners = group.partners.map { dtos.getValue(it.id) },
                        )
                    },
            )
        }

    override suspend fun get(id: Long): BusinessPartnerDto.ResponseDto? =
        tx.run {
            partners.findByIdFollowingMerges(id)?.let { party -> toDtos(listOf(party)).getValue(party.id) }
        }

    override suspend fun merge(
        survivorId: Long,
        losingId: Long,
        actingEmployeeId: String?,
    ) {
        // Captured HERE, before any transaction — same discipline and same reason as the TSE queue's
        // request-backed entry points. A merge is request-backed too: its only caller is
        // `PartnerRoutes`' POST /merge. MDC is thread-local and `recordMerge` opens its own
        // transaction two steps down, where reading it can find another thread's context, or none.
        val traceId = MDC.get(TRACE_ID_MDC_KEY)
        requireDistinct(survivorId, losingId)
        val summary = tx.run(write = true) { applyMerge(survivorId, losingId) }
        val actorNumber = actingEmployeeId?.let { id -> tx.run { employeeNumberOf(id) } }
        recordMerge(survivorId, losingId, actingEmployeeId, actorNumber, summary, traceId)
    }

    /** The DTOs of [parties], keyed by id, with role flags and IBANs read in one batch each. */
    private fun toDtos(parties: List<BusinessPartnerRecord>): Map<Long, BusinessPartnerDto.ResponseDto> {
        val ids = parties.map { it.id }
        val flags = partners.roleFlagsFor(ids)
        val ibans = suppliers.bankAccountsFor(ids)
        return parties.associate { party ->
            party.id to party.toDto(flags[party.id] ?: PartnerRoleFlags.NONE, ibans[party.id].orEmpty().map { it.iban })
        }
    }

    private fun requireDistinct(
        survivorId: Long,
        losingId: Long,
    ) {
        if (survivorId == losingId) {
            throw PosException(
                PosErrorCode.INVALID_REQUEST,
                HttpStatusCode.BadRequest,
                "A partner cannot be merged into itself",
            )
        }
    }

    /**
     * The whole write, inside one transaction, in Decision 12's order (see the class KDoc): every read,
     * then every refusal, then the writes. Returns what the audit entry needs.
     */
    private fun applyMerge(
        survivorId: Long,
        losingId: Long,
    ): MergeSummary {
        val survivor = requirePartner(survivorId)
        val loser = requirePartner(losingId)
        val survivorCreditor = suppliers.creditorRoleFor(survivorId)
        val losingCreditor = suppliers.creditorRoleFor(losingId)
        val survivorDebtor = debtors.findByPartnerId(survivorId)
        val losingDebtor = debtors.findByPartnerId(losingId)

        requireUnmerged(survivor, loser)
        // `supplier` carries `UNIQUE (partner_id)`, so two creditor roles cannot both survive. Which one
        // does decides the creditor number the DATEV export writes and which invoices stay attached — a
        // judgement with fiscal reach, so it is refused rather than guessed.
        if (survivorCreditor != null && losingCreditor != null) {
            throw PosException(
                PosErrorCode.PARTNER_MERGE_CREDITOR_CONFLICT,
                HttpStatusCode.Conflict,
                "Both partners carry a creditor role; merge the creditors first",
            )
        }
        // `debtor.partner_id` is unique too. Refused like the creditor case, before any write — it used
        // to fail on the unique index as a 500 (E2E round 4, R4-11).
        if (survivorDebtor != null && losingDebtor != null) {
            throw PosException(
                PosErrorCode.PARTNER_MERGE_DEBTOR_CONFLICT,
                HttpStatusCode.Conflict,
                "Both partners carry a debtor role; merge the debtors first",
            )
        }

        losingDebtor?.let { debtors.movePartner(it.id, survivorId) }
        losingCreditor?.let { suppliers.movePartner(it.id, survivorId) }
        // The same IBAN entered on both sides is one account: the loser's copy is dropped, the rest move.
        suppliers.moveBankAccounts(fromPartnerId = losingId, toPartnerId = survivorId)
        partners.markMerged(losingId = losingId, survivorId = survivorId)

        return MergeSummary(survivorName = survivor.name, losingName = loser.name)
    }

    /**
     * Merging into or out of an already-merged party would build a chain that no screen shows and that
     * the pointer-following read has to walk. One hop stays legible.
     */
    private fun requireUnmerged(
        survivor: BusinessPartnerRecord,
        loser: BusinessPartnerRecord,
    ) {
        if (survivor.mergedIntoPartnerId != null || loser.mergedIntoPartnerId != null) {
            throw PosException(
                PosErrorCode.INVALID_REQUEST,
                HttpStatusCode.BadRequest,
                "An already-merged partner cannot be merged again",
            )
        }
    }

    /**
     * Master data with fiscal reach, so every merge is recorded.
     *
     * Outside the transaction above because [TransactionAuditService.logTransaction] opens its own.
     * With no principal the entry is attributed the way the queue worker attributes its unattended
     * TSE writes — employee `SYSTEM`, authorization `AUTOMATIC` — rather than to a made-up operator.
     * `transaction_audit_log.employee_id` is a plain varchar, not a foreign key, so no employee row
     * has to exist for either form.
     */
    private suspend fun recordMerge(
        survivorId: Long,
        losingId: Long,
        actingEmployeeId: String?,
        actorNumber: String?,
        summary: MergeSummary,
        traceId: String?,
    ) {
        val actor = actingEmployeeId ?: SYSTEM_EMPLOYEE_ID
        auditService.logTransaction(
            employeeId = actor,
            // The employee NUMBER, as every other audit writer stores it — this column used to get
            // the UUID, which the audit screen then printed (E2E round 4, R4-9). An id that names no
            // employee (or SYSTEM) is kept as it is rather than invented.
            employeeNumber = actorNumber ?: actor,
            authorizationType =
                if (actingEmployeeId == null) {
                    AUTOMATIC_AUTHORIZATION
                } else {
                    TransactionAuditDto.AuthorizationType.DIRECT.name
                },
            authorizingManagerId = actor,
            operation = TransactionAuditDto.TransactionOperation.MERGE_BUSINESS_PARTNER.name,
            entityType = "business_partner",
            entityId = survivorId.toString(),
            entityName = summary.survivorName,
            beforeState = mapOf("losingId" to losingId.toString(), "losingName" to summary.losingName),
            afterState = mapOf("survivorId" to survivorId.toString(), "survivorName" to summary.survivorName),
            reason = "Business partners declared the same company",
            traceId = traceId,
        )
    }

    /** The employee number for [employeeId], or null when it names no employee. Needs a transaction. */
    private fun employeeNumberOf(employeeId: String): String? =
        runCatching { UUID.fromString(employeeId) }
            .getOrNull()
            ?.let { employees.getEmployeeById(it)?.employeeNumber }

    private fun requirePartner(id: Long): BusinessPartnerRecord =
        partners.findById(id)
            ?: throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "Business partner $id not found",
            )

    /** What the audit entry needs, read while the transaction is still open. */
    private data class MergeSummary(
        val survivorName: String,
        val losingName: String,
    )

    private companion object {
        /** How `TseSigningQueueServiceImpl` attributes a write with no principal behind it. */
        const val SYSTEM_EMPLOYEE_ID = "SYSTEM"

        /**
         * Not a [TransactionAuditDto.AuthorizationType] value: that enum has no unattended member,
         * and the queue worker already writes this literal for the same situation.
         */
        const val AUTOMATIC_AUTHORIZATION = "AUTOMATIC"

        /**
         * Mirrors `TRACE_ID_MDC_KEY` (platform-server, TraceIdMdcKey.kt), as `ExceptionConverter` and
         * `TseSigningQueueServiceImpl` do — this module must not depend on Ktor either.
         */
        const val TRACE_ID_MDC_KEY = "traceId"
    }
}
