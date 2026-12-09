/**
 * Implementation of VatService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from Result<T, Error> in Stage B Batch 4.
 */
package org.example.project.features.setup.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.setup.VatDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.payment.domain.service.VatRateAdmission
import org.example.project.features.payment.domain.service.VatService
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.setup.mapper.toVatResponse
import org.example.project.infrastructure.errors.PosException
import org.example.project.money.Decimal
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.example.project.utils.toDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal

/**
 * Concrete implementation of VatService with German tax compliance validation.
 *
 * Reads run in one [Transactor] transaction; each write runs in [OperationAuditor.mutate], which owns
 * its transaction and writes the entry-log row (the `ERROR` row on failure) exactly as before.
 */
class VatServiceImpl(
    private val vatRepository: VatRepository,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
    private val admission: VatRateAdmission,
) : VatService {
    private val logger = LoggerFactory.getLogger(VatServiceImpl::class.java)

    override suspend fun getAllVatRates(): List<VatDto.VatResponseDto> =
        tx.run {
            val vats = vatRepository.findAll()
            logger.debug("getAllVatRates: retrieved {} VAT rates", vats.size)
            vats.map { it.toVatResponse(isReferenced = !vatRepository.canDelete(it.id)) }
        }

    override suspend fun createVatRate(
        employeeId: String,
        request: VatDto.CreateVatRequestDto,
    ): VatDto.VatResponseDto =
        auditor.mutate(
            spec = AuditSpec(context = "createVatRate(employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.VAT,
                    logOperation = LogOperation.CREATE,
                    extractLogData = { dto ->
                        EntryLogData(dto.vatId, dto.vatClass, "Created VAT rate '${dto.vatClass}' at ${dto.vatRate}%")
                    },
                ),
        ) {
            try {
                request.validate()
            } catch (e: IllegalArgumentException) {
                throw validationFailed(e.message ?: "Invalid request")
            }

            admission.requireMappable(request.vatRate)

            if (vatRepository.vatClassExists(request.vatClass)) {
                throw vatClassAlreadyTaken(request.vatClass)
            }

            val vat = vatRepository.create(request.vatId, request.vatClass, request.vatRate.toRateDecimal())
            logger.info("createVatRate: created VAT rate with id={}", vat.id)
            vat.toVatResponse()
        }

    override suspend fun updateVatRate(
        employeeId: String,
        vatId: String,
        request: VatDto.UpdateVatRequestDto,
    ): VatDto.VatResponseDto =
        auditor.mutate(
            spec = AuditSpec(context = "updateVatRate(vatId=$vatId, employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.VAT,
                    logOperation = LogOperation.UPDATE,
                    extractLogData = { dto ->
                        EntryLogData(dto.vatId, dto.vatClass, "Updated VAT rate '${dto.vatClass}' to ${dto.vatRate}%")
                    },
                ),
        ) {
            try {
                request.validate()
            } catch (e: IllegalArgumentException) {
                throw validationFailed(e.message ?: "Invalid request")
            }

            request.vatRate?.let { rate -> admission.requireMappable(rate) }

            if (!request.hasChanges()) {
                logger.debug("updateVatRate: no changes provided for vatId={}", vatId)
                val current = vatRepository.findById(vatId) ?: throw vatCodeUnknown(vatId)
                return@mutate current.toVatResponse(isReferenced = !vatRepository.canDelete(vatId))
            }

            request.vatClass?.let { newVatClass ->
                val existing = vatRepository.findByVatClass(newVatClass)
                if (existing != null && existing.id != vatId) {
                    throw vatClassAlreadyTaken(newVatClass)
                }
            }

            val vatRate = request.vatRate?.toRateDecimal()

            // Round-4 KABS-3: DSFinV-K Tz 3.2.6 — the rate booked is the one that applied „im
            // Zeitpunkt der Erfassung des Geschäftsvorfalls"; historical rates get their own IDs
            // (>= 11), they do not overwrite the current one. OrderItem.vat is a LIVE FK, so
            // mutating a referenced row retroactively re-keys and re-nets already-closed
            // businesscases while transactions_vat keeps its frozen amounts — the same closing then
            // exports two different VAT decompositions for one key, and a delivered closing changes
            // its figures on re-export. Same predicate as deleteVatRate's canDelete.
            //
            // Only the RATE is frozen. A vatClass rename carries no fiscal meaning and stays
            // allowed, and re-submitting the identical rate is a no-op rather than a rejection, so a
            // client that PUTs the whole entity back is unaffected. "Identical" is numeric
            // (Decimal.compareTo): 0.19 and the stored 0.1900 are the same rate.
            //
            // Historisation path (already available, no schema change): create a NEW Vat row for the
            // new statutory rate and repoint VatMappingConfig, which resolves by primary key —
            // ProductTable carries no vat FK, so no product needs touching. The old row keeps
            // serving historical OrderItems untouched.
            val existing = vatRepository.findById(vatId) ?: throw vatCodeUnknown(vatId)
            val rateChanges = vatRate != null && vatRate.compareTo(existing.vatRate) != 0
            if (rateChanges && !vatRepository.canDelete(vatId)) {
                throw rateIsReferenced(vatId)
            }

            val vat = vatRepository.update(vatId, request.vatClass, vatRate) ?: throw vatCodeUnknown(vatId)
            logger.info("updateVatRate: updated VAT rate vatId={}", vatId)
            vat.toVatResponse(isReferenced = !vatRepository.canDelete(vatId))
        }

    override suspend fun deleteVatRate(
        employeeId: String,
        vatId: String,
    ): String =
        auditor.mutate(
            spec = AuditSpec(context = "deleteVatRate(vatId=$vatId, employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.VAT,
                    logOperation = LogOperation.DELETE,
                    extractLogData = { vatClassName ->
                        EntryLogData(vatId, vatClassName, "Deleted VAT rate '$vatClassName'")
                    },
                ),
        ) {
            // Existence before the reference check: canDelete() only counts referencing rows (order items,
            // bill VAT rows, closings' VAT totals), so an unknown id would trivially pass it. Without the
            // bill and closing rows a rate on a bill or closing that no order item uses passed the check
            // and then failed on the foreign key: a raw 500 (slice-5 ruling Q3 (c)).
            val vat = vatRepository.findById(vatId) ?: throw vatCodeUnknown(vatId)
            if (!vatRepository.canDelete(vatId)) {
                throw deleteHasReferences("VatRate is referenced by order items, bills or closings and cannot be deleted")
            }
            vatRepository.delete(vatId)
            logger.info("deleteVatRate: deleted VAT rate vatId={}", vatId)
            vat.vatClass
        }

    /** A request rate (a `Double` fraction) as the exact decimal its text spells (`0.07`, `1.0E-4`). */
    private fun Double.toRateDecimal(): Decimal = BigDecimal(toString()).toDecimal()

    // --- PosException helpers ---

    private fun vatCodeUnknown(code: String) =
        PosException(
            PosErrorCode.VAT_CODE_UNKNOWN,
            HttpStatusCode.NotFound,
            "Vat code '$code' not found",
        )

    private fun vatClassAlreadyTaken(cls: String) =
        PosException(
            PosErrorCode.VAT_CLASS_ALREADY_TAKEN,
            HttpStatusCode.Conflict,
            "Vat class '$cls' already exists",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )

    private fun deleteHasReferences(msg: String) =
        PosException(
            PosErrorCode.DELETE_HAS_REFERENCES,
            HttpStatusCode.Conflict,
            msg,
        )

    /** KABS-3: a rate carrying recorded turnover is frozen; the operator must historise instead. */
    private fun rateIsReferenced(vatId: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.Conflict,
            "VAT rate '$vatId' is referenced by recorded turnover and its rate cannot be changed " +
                "(DSFinV-K Tz 3.2.6). Create a new VAT rate for the new statutory rate and repoint " +
                "the VAT mapping; the existing rate stays valid for historical Geschäftsvorfälle.",
        )
}
