package org.example.project.features.supplier.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.supplier.SupplierDto
import org.example.project.core.error.FieldError
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.partner.data.repository.canonicalVatId
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.supplier.domain.mapper.toDto
import org.example.project.features.supplier.domain.models.NewSupplier
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.features.supplier.domain.models.SupplierRoleChange
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.features.supplier.domain.repository.SupplierSort
import org.example.project.features.supplier.domain.service.SupplierService
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal

/**
 * See [SupplierService]. Every method maps inside one [Transactor.run]; the repository opens none, and
 * the mapper runs no query.
 */
class SupplierServiceImpl(
    private val repository: SupplierRepository,
    private val partners: BusinessPartnerRepository,
    private val configManager: IShopConfigurationManager,
    private val tx: Transactor,
) : SupplierService {
    override suspend fun list(
        provisionalOnly: Boolean,
        search: String?,
        sort: SupplierSort,
        ascending: Boolean,
        limit: Int,
        offset: Long,
    ): SupplierDto.ListResponseDto {
        val currency = configManager.getDefaultCurrency()
        // One boundary for both uses: the same instant orders the list and sums the column it is
        // ordered by, so the ordering can never disagree with the figure beside it.
        val yearStart = startOfCurrentYear()
        return tx.run {
            val suppliers = repository.list(provisionalOnly, search, sort, ascending, yearStart, limit, offset)
            val ids = suppliers.map { it.id }
            val openTotals = repository.openTotalsFor(ids)
            val ytdSpend = repository.ytdSpendFor(ids, yearStart)
            val ibans = repository.bankAccountsFor(suppliers.map { it.partnerId })
            SupplierDto.ListResponseDto(
                items =
                    suppliers.map { supplier ->
                        supplier.toDto(
                            knownIbans = ibans[supplier.partnerId].orEmpty().map { it.iban },
                            openTotal = openTotals[supplier.id] ?: BigDecimal.ZERO,
                            ytdSpend = ytdSpend[supplier.id] ?: BigDecimal.ZERO,
                            currency = currency,
                        )
                    },
                total = repository.count(provisionalOnly, search),
            )
        }
    }

    override suspend fun get(id: Long): SupplierDto.ResponseDto {
        val currency = configManager.getDefaultCurrency()
        val yearStart = startOfCurrentYear()
        return tx.run {
            val supplier = requireSupplier(id)
            val ids = listOf(id)
            supplier.toDto(
                knownIbans = knownIbansOf(supplier),
                openTotal = repository.openTotalsFor(ids)[id] ?: BigDecimal.ZERO,
                ytdSpend = repository.ytdSpendFor(ids, yearStart)[id] ?: BigDecimal.ZERO,
                currency = currency,
            )
        }
    }

    /** First instant of the current calendar year, for the [SupplierDto.ResponseDto.ytdSpend] window. */
    private fun startOfCurrentYear(): LocalDateTime = LocalDateTime(currentTimeStamp().year, 1, 1, 0, 0)

    override suspend fun create(request: SupplierDto.CreateRequestDto): SupplierDto.ResponseDto {
        rejectInvalid(request.validate())
        val created =
            tx.run(write = true) {
                requireVatIdFree(request.vatId)
                val shopId = checkNotNull(repository.firstShopId()) { "No shop configured" }
                repository.create(
                    NewSupplier(
                        party =
                            NewBusinessPartner(
                                shopId = shopId,
                                name = request.name.trim(),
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
                        isProvisional = false,
                        creditorNo = request.creditorNo,
                        // A blank is the same statement as no identifier recorded; storing "" would
                        // look like a recorded creditor id and make matching signal 3 fire on nothing.
                        sepaCreditorId = request.sepaCreditorId?.takeIf { it.isNotBlank() },
                        defaultAccountNo = request.defaultAccountNo,
                        defaultBuCode = request.defaultBuCode,
                        defaultCostCenter = request.defaultCostCenter,
                        paymentTermsDays = request.paymentTermsDays,
                        notes = request.notes,
                    ),
                )
            }
        // A new party has no IBANs yet.
        return created.toDto(knownIbans = emptyList())
    }

    override suspend fun update(
        id: Long,
        request: SupplierDto.UpdateRequestDto,
    ): SupplierDto.ResponseDto {
        rejectInvalid(request.validate())
        return tx.run(write = true) {
            val supplier = requireSupplier(id)
            // Canonicalized *before* the comparison below, not after: an edit that only
            // re-spaces the VAT id must read as unchanged, or the uniqueness pre-check would run,
            // find this very supplier as the owner of the id, and report SUPPLIER_VAT_ID_TAKEN
            // against the row being edited.
            val newVatId = canonicalVatId(request.vatId)
            // Only when it actually moves: re-checking an unchanged VAT ID would find this very row
            // and reject every other edit the operator makes. Compared against the party, which is
            // where the VAT ID lives and what `findByVatId` searches.
            if (newVatId != supplier.party.vatId) requireVatIdFree(newVatId)
            // Two rows are edited: the party carries the identity (and the DTO reports it), the role
            // the creditor-specific fields.
            partners.updateIdentity(
                supplier.partnerId,
                PartnerIdentityChange(
                    name = request.name.trim(),
                    legalName = request.legalName,
                    vatId = newVatId,
                    taxNumber = request.taxNumber,
                    street = request.street,
                    zip = request.zip,
                    city = request.city,
                    country = request.country,
                    email = request.email,
                    phone = request.phone,
                ),
            )
            repository.updateRole(
                id,
                SupplierRoleChange(
                    creditorNo = request.creditorNo,
                    // Blank → null, as on create.
                    sepaCreditorId = request.sepaCreditorId?.takeIf { it.isNotBlank() },
                    defaultAccountNo = request.defaultAccountNo,
                    defaultBuCode = request.defaultBuCode,
                    defaultCostCenter = request.defaultCostCenter,
                    paymentTermsDays = request.paymentTermsDays,
                    notes = request.notes,
                    isActive = request.isActive,
                    // An operator who checked the details has confirmed the supplier.
                    isProvisional = false,
                ),
            )
            val updated = requireSupplier(id)
            updated.toDto(knownIbans = knownIbansOf(updated))
        }
    }

    private fun knownIbansOf(supplier: SupplierRecord): List<String> =
        repository.bankAccountsFor(listOf(supplier.partnerId))[supplier.partnerId].orEmpty().map { it.iban }

    private fun requireSupplier(id: Long): SupplierRecord =
        repository.findById(id)
            ?: throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "Supplier $id not found",
            )

    /**
     * The only guard left on a duplicate VAT ID, and therefore no longer a convenience.
     *
     * `supplier_vat_id_unique` is gone with `supplier.vat_id`, and it was deliberately *not*
     * replaced by a unique index on `business_partner.vat_id` — two parties may share one until a
     * human merges them. So this check is the whole of `SUPPLIER_VAT_ID_TAKEN`, and its meaning is
     * now "a creditor already exists for the company with this VAT ID", which is exactly what the
     * create dialog renders next to the VAT field.
     */
    private fun requireVatIdFree(vatId: String?) {
        val key = vatId?.takeIf { it.isNotBlank() } ?: return
        val owner = repository.findByVatId(key) ?: return
        throw PosException(
            PosErrorCode.SUPPLIER_VAT_ID_TAKEN,
            HttpStatusCode.Conflict,
            "Supplier ${owner.id} already carries VAT ID $key",
        )
    }

    private fun rejectInvalid(fields: List<String>) {
        if (fields.isEmpty()) return
        throw PosException(
            PosErrorCode.INVALID_REQUEST,
            HttpStatusCode.BadRequest,
            "Invalid supplier: ${fields.joinToString()}",
            fields = fields.map { FieldError(field = it, code = fieldErrorCode(it)) },
        )
    }

    /** A blank name is missing; a malformed e-mail is the wrong shape. */
    private fun fieldErrorCode(field: String): String = if (field == SupplierDto.FIELD_EMAIL) "INVALID_FORMAT" else "REQUIRED"
}
