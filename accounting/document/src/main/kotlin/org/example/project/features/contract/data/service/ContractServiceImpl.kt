package org.example.project.features.contract.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.contract.ContractAlertDto
import org.example.project.core.domain.dto.contract.ContractDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.contract.domain.models.ContractInstalmentRecord
import org.example.project.features.contract.domain.models.ContractInstalmentStatus
import org.example.project.features.contract.domain.models.ContractInterval
import org.example.project.features.contract.domain.models.ContractRecord
import org.example.project.features.contract.domain.repository.ContractRepository
import org.example.project.features.contract.domain.repository.ContractValues
import org.example.project.features.contract.domain.service.ContractService
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.toExactDecimalString
import java.math.BigDecimal

/**
 * See [ContractService]. Every method maps inside one [Transactor.run]; the repository opens none and
 * returns records, so the mapping runs no query of its own. The currency and `today` are read once,
 * before the transaction, so statuses, alerts and dates of one response agree.
 *
 * Money is parsed with `toBigDecimalOrNull` and written back with `toExactDecimalString`, never
 * `toDecimalString`, which pins scale 2 and would round a `DECIMAL(19,4)` amount on its way out.
 *
 * The single shop is resolved here rather than taken from the path, the way
 * `BookkeepingStartServiceImpl` does it — no endpoint in this feature makes the client carry a
 * shopId.
 */
class ContractServiceImpl(
    private val repository: ContractRepository,
    private val shops: ShopInfoRepository,
    private val configManager: IShopConfigurationManager,
    private val tx: Transactor,
) : ContractService {
    /** What every contract row of one response is rendered against. */
    private data class Rendering(
        val today: LocalDate,
        val currency: String,
        val supplierNames: Map<Long, String>,
    )

    override suspend fun list(
        includeInactive: Boolean,
        search: String?,
    ): ContractDto.ListResponseDto {
        // Resolved before the transaction: it reads the shop configuration through its own one.
        val currency = configManager.getDefaultCurrency()
        val today = currentTimeStamp().date
        return tx.run {
            val contracts = repository.list(includeInactive, search)
            // One lookup for the whole page rather than one per contract: both derived dates need
            // every instalment, and asking per row is an N+1 that grows with the contract count.
            val instalments = repository.instalmentsForContracts(contracts.map { it.id })
            val alerts = alertsByContract(contracts, instalments, today)
            val rendering = Rendering(today, currency, repository.supplierNamesFor(contracts.mapNotNull { it.supplierId }))
            val items =
                contracts.map {
                    it.toDto(
                        instalments = instalments[it.id].orEmpty(),
                        alertCount = alerts[it.id].orEmpty().size,
                        rendering = rendering,
                    )
                }
            ContractDto.ListResponseDto(items = items, total = items.size.toLong())
        }
    }

    override suspend fun get(id: Long): ContractDto.ResponseDto {
        val currency = configManager.getDefaultCurrency()
        val today = currentTimeStamp().date
        return tx.run { requireContract(id).toDtoWithInstalments(today, currency) }
    }

    override suspend fun create(request: ContractDto.CreateRequestDto): ContractDto.ResponseDto {
        rejectInvalid(request.validate())
        val currency = configManager.getDefaultCurrency()
        val today = currentTimeStamp().date
        return tx.run(write = true) {
            repository.create(requireShopId(), request.toValues()).toDtoWithInstalments(today, currency)
        }
    }

    /** The response renders the stored row, re-read after the write, so its money carries the stored scale. */
    override suspend fun update(
        id: Long,
        request: ContractDto.UpdateRequestDto,
    ): ContractDto.ResponseDto {
        rejectInvalid(request.validate())
        val currency = configManager.getDefaultCurrency()
        val today = currentTimeStamp().date
        return tx.run(write = true) {
            // 404 before the request's references are checked: an unknown contract is the first answer.
            requireContract(id)
            repository.update(id, request.toValues())
            requireContract(id).toDtoWithInstalments(today, currency)
        }
    }

    override suspend fun instalments(contractId: Long): ContractDto.InstalmentListDto {
        val currency = configManager.getDefaultCurrency()
        val today = currentTimeStamp().date
        return tx.run {
            requireContract(contractId)
            val instalments = repository.instalmentsFor(contractId)
            val invoiceNumbers = repository.invoiceNumbersFor(instalments.mapNotNull { it.invoiceId })
            val items = instalments.map { it.toDto(today, currency, invoiceNumbers) }
            ContractDto.InstalmentListDto(items = items, total = items.size.toLong())
        }
    }

    /**
     * **Four batched reads, whatever the number of contracts or instalments**, and it must stay that
     * way: the contracts, their instalments in one `IN` list, every linked invoice's total in one join,
     * and every allocated amount in one `IN` list (each list is chunked at 500 ids, one query per chunk).
     * Asking per instalment would put back an N+1 — this branch has already had to remove two of exactly
     * that shape.
     */
    override suspend fun alerts(): ContractAlertDto.ListResponseDto {
        val currency = configManager.getDefaultCurrency()
        val today = currentTimeStamp().date
        return tx.run {
            val contracts = repository.list(includeInactive = false)
            val instalments = repository.instalmentsForContracts(contracts.map { it.id })
            val alerts = alertsByContract(contracts, instalments, today)
            val items =
                contracts.flatMap { contract ->
                    alerts[contract.id].orEmpty().map { it.toDto(contract, currency) }
                }
            ContractAlertDto.ListResponseDto(items = items, total = items.size.toLong())
        }
    }

    /**
     * Every listed contract's alerts, keyed by contract id.
     *
     * A deactivated contract is skipped rather than derived and discarded: switching one off is the
     * operator saying they no longer want to hear about it, and reporting a count on a row the
     * alerts endpoint deliberately omits would be two answers to one question.
     */
    private fun alertsByContract(
        contracts: List<ContractRecord>,
        instalments: Map<Long, List<ContractInstalmentRecord>>,
        today: LocalDate,
    ): Map<Long, List<ContractAlert>> {
        val active = contracts.filter { it.isActive }
        if (active.isEmpty()) return emptyMap()
        val facts = factsByInstalment(active.flatMap { instalments[it.id].orEmpty() })
        return active.associate { contract ->
            contract.id to
                deriveAlerts(
                    rules = contract.alertRules(),
                    instalments = instalments[contract.id].orEmpty().mapNotNull { facts[it.id] },
                    asOf = today,
                )
        }
    }

    /** The two batched lookups the derivation needs, resolved once for every instalment on the page. */
    private fun factsByInstalment(instalments: List<ContractInstalmentRecord>): Map<Long, InstalmentFacts> {
        val ids = instalments.map { it.id }
        val invoiceTotals = repository.invoiceTotalsForInstalments(ids)
        val allocated = repository.allocatedAmountsForInstalments(ids)
        return instalments.associate { instalment ->
            instalment.id to
                InstalmentFacts(
                    id = instalment.id,
                    dueDate = instalment.dueDate.date,
                    storedStatus = instalment.status,
                    expectedAmount = instalment.expectedAmount,
                    openAmount = instalment.openAmount,
                    hasInvoice = instalment.invoiceId != null,
                    invoiceTotal = invoiceTotals[instalment.id],
                    allocatedTotal = allocated[instalment.id]?.reduce(BigDecimal::add),
                )
        }
    }

    private fun ContractRecord.alertRules(): ContractAlertRules =
        ContractAlertRules(
            expectsInvoice = expectsInvoice,
            expectedAmount = expectedAmount,
            tolerancePct = tolerancePct,
            toleranceAbs = toleranceAbs,
        )

    /** The derivation knows nothing about which contract it ran for, so the identity is added here. */
    private fun ContractAlert.toDto(
        contract: ContractRecord,
        currency: String,
    ): ContractAlertDto.AlertDto =
        ContractAlertDto.AlertDto(
            kind = kind.name,
            contractId = contract.id,
            contractName = contract.name,
            instalmentId = instalmentId,
            dueDate = dueDate.toString(),
            expectedAmount = expectedAmount?.toExactDecimalString(),
            actualAmount = actualAmount?.toExactDecimalString(),
            currency = currency,
        )

    private fun ContractDto.CreateRequestDto.toValues(): ContractValues =
        ContractValues(
            name = name.trim(),
            interval = parseInterval(interval),
            dueDay = dueDay,
            dueWeekday = dueWeekday,
            startDate = parseDate(startDate, "startDate"),
            description = description,
            supplierId = resolveSupplier(supplierId),
            expectedAmount = parseMoney(expectedAmount, "expectedAmount"),
            tolerancePct = parseMoney(tolerancePct, "tolerancePct"),
            toleranceAbs = parseMoney(toleranceAbs, "toleranceAbs"),
            endDate = endDate?.let { parseDate(it, "endDate") },
            noticePeriodDays = noticePeriodDays,
            expectsInvoice = expectsInvoice,
            sepaMandateId = blankToNull(sepaMandateId),
            defaultAccountNo = defaultAccountNo,
            defaultBuCode = defaultBuCode,
            defaultCostCenter = defaultCostCenter,
            documentId = resolveDocument(documentId),
            isActive = true,
        )

    private fun ContractDto.UpdateRequestDto.toValues(): ContractValues =
        ContractValues(
            name = name.trim(),
            interval = parseInterval(interval),
            dueDay = dueDay,
            dueWeekday = dueWeekday,
            startDate = parseDate(startDate, "startDate"),
            description = description,
            supplierId = resolveSupplier(supplierId),
            expectedAmount = parseMoney(expectedAmount, "expectedAmount"),
            tolerancePct = parseMoney(tolerancePct, "tolerancePct"),
            toleranceAbs = parseMoney(toleranceAbs, "toleranceAbs"),
            endDate = endDate?.let { parseDate(it, "endDate") },
            noticePeriodDays = noticePeriodDays,
            expectsInvoice = expectsInvoice,
            sepaMandateId = blankToNull(sepaMandateId),
            defaultAccountNo = defaultAccountNo,
            defaultBuCode = defaultBuCode,
            defaultCostCenter = defaultCostCenter,
            documentId = resolveDocument(documentId),
            isActive = isActive,
        )

    /**
     * The single-contract paths; the list batches its instalments instead.
     *
     * The count is derived here too, so the detail and the list agree — the same batched lookups,
     * over one contract.
     */
    private fun ContractRecord.toDtoWithInstalments(
        today: LocalDate,
        currency: String,
    ): ContractDto.ResponseDto {
        val instalments = repository.instalmentsFor(id)
        val alerts = alertsByContract(listOf(this), mapOf(id to instalments), today)
        val supplierNames = supplierId?.let { repository.supplierNamesFor(listOf(it)) }.orEmpty()
        return toDto(
            instalments = instalments,
            alertCount = alerts[id].orEmpty().size,
            rendering = Rendering(today, currency, supplierNames),
        )
    }

    private fun ContractRecord.toDto(
        instalments: List<ContractInstalmentRecord>,
        alertCount: Int,
        rendering: Rendering,
    ): ContractDto.ResponseDto {
        val derived = instalments.map { it.dueDate.date to it.derivedStatus(rendering.today) }
        return ContractDto.ResponseDto(
            id = id,
            name = name,
            description = description,
            supplierId = supplierId,
            // Through the party: the creditor role no longer carries a name of its own.
            supplierName = supplierId?.let { rendering.supplierNames[it] },
            expectedAmount = expectedAmount?.toExactDecimalString(),
            tolerancePct = tolerancePct?.toExactDecimalString(),
            toleranceAbs = toleranceAbs?.toExactDecimalString(),
            interval = interval,
            dueDay = dueDay,
            dueWeekday = dueWeekday,
            startDate = startDate.date.toString(),
            endDate = endDate?.date?.toString(),
            noticePeriodDays = noticePeriodDays,
            expectsInvoice = expectsInvoice,
            sepaMandateId = sepaMandateId,
            defaultAccountNo = defaultAccountNo,
            defaultBuCode = defaultBuCode,
            defaultCostCenter = defaultCostCenter,
            documentId = documentId,
            isActive = isActive,
            nextDueDate = derived.earliestUnsettled()?.toString(),
            lastPaymentDate = derived.latestPaid()?.toString(),
            currency = rendering.currency,
            alertCount = alertCount,
        )
    }

    /**
     * The earliest instalment still owing. `WAIVED` is excluded along with `PAID`: it was
     * deliberately written off, and reporting it would promise a payment that will never come.
     */
    private fun List<Pair<LocalDate, ContractInstalmentStatus>>.earliestUnsettled(): LocalDate? =
        filterNot { (_, status) ->
            status == ContractInstalmentStatus.PAID || status == ContractInstalmentStatus.WAIVED
        }.minOfOrNull { (dueDate, _) -> dueDate }

    private fun List<Pair<LocalDate, ContractInstalmentStatus>>.latestPaid(): LocalDate? =
        filter { (_, status) -> status == ContractInstalmentStatus.PAID }
            .maxOfOrNull { (dueDate, _) -> dueDate }

    /**
     * [deriveInstalmentStatus] is the only place a status is decided — the instalment list, the next
     * due date and the last payment all read it, so none of the three can drift from the others.
     */
    private fun ContractInstalmentRecord.derivedStatus(today: LocalDate): ContractInstalmentStatus =
        deriveInstalmentStatus(
            stored = status,
            dueDate = dueDate.date,
            openAmount = openAmount,
            expectedAmount = expectedAmount,
            asOf = today,
        )

    /** The stored column is not reported; see [derivedStatus]. */
    private fun ContractInstalmentRecord.toDto(
        today: LocalDate,
        currency: String,
        invoiceNumbers: Map<Long, String>,
    ): ContractDto.InstalmentDto =
        ContractDto.InstalmentDto(
            id = id,
            contractId = contractId,
            dueDate = dueDate.date.toString(),
            expectedAmount = expectedAmount?.toExactDecimalString(),
            openAmount = openAmount?.toExactDecimalString(),
            status = derivedStatus(today).name,
            invoiceId = invoiceId,
            invoiceNumber = invoiceId?.let { invoiceNumbers[it] },
            currency = currency,
        )

    private fun requireContract(id: Long): ContractRecord =
        repository.findById(id)
            ?: throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "Contract $id not found",
            )

    private fun requireShopId(): Long =
        shops.first()?.shopId
            ?: throw PosException(PosErrorCode.SHOP_NOT_FOUND, HttpStatusCode.NotFound, "No shop configured")

    /** Validated through the batched name read the list uses; a supplier always has a named party. */
    private fun resolveSupplier(supplierId: Long?): Long? {
        val key = supplierId ?: return null
        if (key !in repository.supplierNamesFor(listOf(key))) throw badRequest("Unknown supplierId $key")
        return key
    }

    private fun resolveDocument(documentId: Long?): Long? {
        val key = documentId ?: return null
        if (!repository.documentExists(key)) throw badRequest("Unknown documentId $key")
        return key
    }

    /** Stored as the constant's name, so an unknown one must never reach the column. */
    private fun parseInterval(raw: String): ContractInterval =
        ContractInterval.entries.firstOrNull { it.name == raw.trim().uppercase() }
            ?: throw badRequest("interval must be one of ${ContractInterval.entries.joinToString { it.name }}, was '$raw'")

    /** Never `toDouble()`. A blank is the same statement as an absent amount. */
    private fun parseMoney(
        raw: String?,
        field: String,
    ): BigDecimal? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return value.toBigDecimalOrNull() ?: throw badRequest("$field must be a decimal number, was '$raw'")
    }

    /**
     * A blank is the same statement as no identifier recorded. Storing `""` would look like a
     * recorded mandate and make matching signal 3 fire on a direct debit that carries none.
     */
    private fun blankToNull(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

    /** The columns are `datetime`; a contract's dates are days, so they land at midnight. */
    private fun parseDate(
        raw: String,
        field: String,
    ): LocalDateTime {
        val date =
            runCatching { LocalDate.parse(raw.trim()) }.getOrNull()
                ?: throw badRequest("$field must be an ISO date (yyyy-MM-dd), was '$raw'")
        return LocalDateTime(date, LocalTime(0, 0))
    }

    private fun rejectInvalid(fields: List<String>) {
        if (fields.isEmpty()) return
        throw badRequest("Invalid contract: ${fields.joinToString()}")
    }

    private fun badRequest(message: String) = PosException(PosErrorCode.INVALID_REQUEST, HttpStatusCode.BadRequest, message)
}
