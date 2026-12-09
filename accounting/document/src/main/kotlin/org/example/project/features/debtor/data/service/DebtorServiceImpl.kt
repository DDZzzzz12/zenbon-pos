package org.example.project.features.debtor.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.debtor.DebtorDto
import org.example.project.core.error.FieldError
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.debtor.domain.mapper.toDto
import org.example.project.features.debtor.domain.models.DebtorRecord
import org.example.project.features.debtor.domain.models.DebtorRoleChange
import org.example.project.features.debtor.domain.models.NewDebtor
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.debtor.domain.service.DebtorService
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.errors.PosException

/**
 * See [DebtorService]. Every method runs in one [Transactor.run] and maps records there; the repositories open
 * no transaction and the mapper runs no query.
 *
 * The debtor-number and VAT-id refusals are check-then-insert and take no lock: two concurrent creates with the
 * same number can both pass (the column is deliberately not unique), exactly as before.
 */
class DebtorServiceImpl(
    private val repository: DebtorRepository,
    private val shops: ShopInfoRepository,
    private val tx: Transactor,
) : DebtorService {
    override suspend fun list(
        activeOnly: Boolean,
        search: String?,
        limit: Int,
        offset: Long,
    ): DebtorDto.ListResponseDto =
        tx.run {
            DebtorDto.ListResponseDto(
                items =
                    repository.list(activeOnly, search, limit, offset).map {
                        it.toDto(salesInvoiceCount = repository.salesInvoiceCount(it.id))
                    },
                total = repository.count(activeOnly, search),
            )
        }

    override suspend fun get(id: Long): DebtorDto.ResponseDto =
        tx.run {
            val debtor = requireDebtor(id)
            debtor.toDto(salesInvoiceCount = repository.salesInvoiceCount(id))
        }

    override suspend fun create(request: DebtorDto.CreateRequestDto): DebtorDto.ResponseDto {
        rejectInvalid(request.validate())
        return tx.run(write = true) {
            requireNumberFree(request.debtorNo, selfId = null)
            requireVatIdFree(request.vatId, selfId = null)
            repository
                .create(
                    NewDebtor(
                        party =
                            NewBusinessPartner(
                                shopId = requireShopId(),
                                name = request.name,
                                legalName = request.legalName,
                                vatId = request.vatId,
                                taxNumber = request.taxNumber,
                                street = request.street,
                                zip = request.zip,
                                city = request.city,
                                country = request.country,
                                email = request.email,
                                phone = request.phone,
                            ),
                        debtorNo = request.debtorNo,
                        paymentTermsDays = request.paymentTermsDays,
                        defaultRevenueAccountNo = request.defaultRevenueAccountNo,
                        defaultBuCode = request.defaultBuCode,
                        einvoiceFormat = request.einvoiceFormat,
                        notes = request.notes,
                    ),
                ).toDto()
        }
    }

    override suspend fun update(
        id: Long,
        request: DebtorDto.UpdateRequestDto,
    ): DebtorDto.ResponseDto {
        rejectInvalid(request.validate())
        return tx.run(write = true) {
            requireDebtor(id)
            requireNumberFree(request.debtorNo, selfId = id)
            requireVatIdFree(request.vatId, selfId = id)
            repository.update(
                id = id,
                identity =
                    PartnerIdentityChange(
                        name = request.name,
                        legalName = request.legalName,
                        vatId = request.vatId,
                        taxNumber = request.taxNumber,
                        street = request.street,
                        zip = request.zip,
                        city = request.city,
                        country = request.country,
                        email = request.email,
                        phone = request.phone,
                    ),
                role =
                    DebtorRoleChange(
                        debtorNo = request.debtorNo,
                        paymentTermsDays = request.paymentTermsDays,
                        defaultRevenueAccountNo = request.defaultRevenueAccountNo,
                        defaultBuCode = request.defaultBuCode,
                        notes = request.notes,
                        isActive = request.isActive,
                        einvoiceFormat = request.einvoiceFormat,
                    ),
            )
            requireDebtor(id).toDto(salesInvoiceCount = repository.salesInvoiceCount(id))
        }
    }

    override suspend fun delete(id: Long) {
        tx.run(write = true) {
            requireDebtor(id)
            val invoices = repository.salesInvoiceCount(id)
            if (invoices > 0) {
                throw PosException(
                    PosErrorCode.DEBTOR_IN_USE,
                    HttpStatusCode.Conflict,
                    "Debtor $id is referenced by $invoices invoice(s) and can only be deactivated",
                )
            }
            repository.delete(id)
        }
    }

    private fun requireDebtor(id: Long): DebtorRecord =
        repository.findById(id)
            ?: throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "Debtor $id not found",
            )

    /** The shop a new debtor belongs to: the lowest shop id. */
    private fun requireShopId(): Long =
        shops.first()?.shopId
            ?: throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "Shop info not found",
            )

    /**
     * [selfId] is the row being edited, if any. Without it, re-checking a debtor's own unchanged
     * number finds that very row and rejects every other edit the operator makes.
     */
    private fun requireNumberFree(
        debtorNo: String?,
        selfId: Long?,
    ) {
        val candidate = debtorNo?.trim()?.takeIf { it.isNotBlank() } ?: return
        val owner = repository.findByDebtorNo(candidate) ?: return
        if (owner.id == selfId) return
        throw PosException(
            PosErrorCode.DEBTOR_NUMBER_TAKEN,
            HttpStatusCode.Conflict,
            "Debtor ${owner.id} already carries debtor number $candidate",
        )
    }

    /** Same self-exclusion as [requireNumberFree]; the repository canonicalises spacing and case. */
    private fun requireVatIdFree(
        vatId: String?,
        selfId: Long?,
    ) {
        val candidate = vatId?.takeIf { it.isNotBlank() } ?: return
        val owner = repository.findByVatId(candidate) ?: return
        if (owner.id == selfId) return
        throw PosException(
            PosErrorCode.DEBTOR_VAT_ID_TAKEN,
            HttpStatusCode.Conflict,
            "Debtor ${owner.id} already carries VAT ID $candidate",
        )
    }

    private fun rejectInvalid(fields: List<String>) {
        if (fields.isEmpty()) return
        throw PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            "Invalid or missing: ${fields.joinToString()}",
            fields = fields.map { FieldError(field = it, code = fieldErrorCode(it)) },
        )
    }

    /** A blank name is missing; a malformed e-mail ([DebtorDto.FIELD_EMAIL]) is the wrong shape. */
    private fun fieldErrorCode(field: String): String = if (field == DebtorDto.FIELD_EMAIL) "INVALID_FORMAT" else "REQUIRED"
}
