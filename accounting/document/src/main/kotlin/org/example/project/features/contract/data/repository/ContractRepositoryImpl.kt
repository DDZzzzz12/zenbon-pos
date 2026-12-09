package org.example.project.features.contract.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.db.UniqueKey
import org.example.project.features.contract.domain.models.ContractInstalmentRecord
import org.example.project.features.contract.domain.models.ContractRecord
import org.example.project.features.contract.domain.repository.ContractRepository
import org.example.project.features.contract.domain.repository.ContractValues
import org.example.project.money.Decimal
import java.math.BigDecimal

/**
 * The unique key that makes instalment generation idempotent per `(contract_id, due_date)`. Two generator
 * runs interleaving can only make the second run's insert hit it.
 */
val CONTRACT_INSTALMENT_DUE_KEY =
    UniqueKey("contract_instalment", listOf("contract_id", "due_date"), "contract_instalment_contract_id_due_date_unique")

/**
 * [ContractRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 * `created_at` and `updated_at` are stamped from [clock]; inserts read the stored row back.
 *
 * Money crosses into the records as [BigDecimal] at the stored scale (the adapter decodes at scale 4) and
 * is written as [Decimal], which the adapter rounds HALF_UP to scale 4. `IN` lists are chunked at
 * [IN_LIST_CHUNK] ids.
 */
class ContractRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
) : ContractRepository {
    private val queries = AccountingDatabases.create(engine.driver).contractQueries

    override fun activeContracts(): List<ContractRecord> = queries.selectActiveContracts(::toContractRecord).executeAsList()

    override fun create(
        shopId: Long,
        values: ContractValues,
    ): ContractRecord {
        queries.insertContract(
            shopId = shopId,
            supplierId = values.supplierId,
            name = values.name,
            description = values.description,
            expectedAmount = toMoney(values.expectedAmount),
            tolerancePct = toMoney(values.tolerancePct),
            toleranceAbs = toMoney(values.toleranceAbs),
            interval = values.interval.name,
            dueDay = values.dueDay.toLong(),
            dueWeekday = values.dueWeekday?.toLong(),
            startDate = values.startDate,
            endDate = values.endDate,
            noticePeriodDays = values.noticePeriodDays?.toLong(),
            expectsInvoice = values.expectsInvoice,
            sepaMandateId = values.sepaMandateId,
            defaultAccountNo = values.defaultAccountNo,
            defaultBuCode = values.defaultBuCode,
            defaultCostCenter = values.defaultCostCenter,
            documentId = values.documentId,
            isActive = values.isActive,
            createdAt = clock(),
        )
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted contract not found" }
    }

    /** `updated_at` is stamped here so no caller can replace the fields without it. */
    override fun update(
        id: Long,
        values: ContractValues,
    ) {
        queries.updateContract(
            supplierId = values.supplierId,
            name = values.name,
            description = values.description,
            expectedAmount = toMoney(values.expectedAmount),
            tolerancePct = toMoney(values.tolerancePct),
            toleranceAbs = toMoney(values.toleranceAbs),
            interval = values.interval.name,
            dueDay = values.dueDay.toLong(),
            dueWeekday = values.dueWeekday?.toLong(),
            startDate = values.startDate,
            endDate = values.endDate,
            noticePeriodDays = values.noticePeriodDays?.toLong(),
            expectsInvoice = values.expectsInvoice,
            sepaMandateId = values.sepaMandateId,
            defaultAccountNo = values.defaultAccountNo,
            defaultBuCode = values.defaultBuCode,
            defaultCostCenter = values.defaultCostCenter,
            documentId = values.documentId,
            isActive = values.isActive,
            updatedAt = clock(),
            id = id,
        )
    }

    override fun findById(id: Long): ContractRecord? = queries.selectContractById(id, ::toContractRecord).executeAsOneOrNull()

    override fun findByIds(ids: Collection<Long>): Map<Long, ContractRecord> =
        chunked(ids)
            .flatMap { chunk -> queries.selectContractsByIds(chunk, ::toContractRecord).executeAsList() }
            .associateBy { it.id }

    /**
     * A blank term is **not** a filter — the trim-to-null is what stops an empty search box from emptying
     * the list.
     */
    override fun list(
        includeInactive: Boolean,
        search: String?,
    ): List<ContractRecord> {
        val term = search?.trim()?.takeIf { it.isNotEmpty() }
        return queries
            .selectContracts(
                includeInactive = if (includeInactive) "Y" else "N",
                pattern = term?.let { "%${it.lowercase()}%" },
                mapper = ::toContractRecord,
            ).executeAsList()
    }

    override fun instalmentsFor(contractId: Long): List<ContractInstalmentRecord> =
        queries.selectInstalmentsByContract(contractId, ::toInstalmentRecord).executeAsList()

    /**
     * Chunked by contract, so every contract's rows sit in one chunk and keep their `due_date, id` order.
     */
    override fun instalmentsForContracts(contractIds: List<Long>): Map<Long, List<ContractInstalmentRecord>> =
        chunked(contractIds)
            .flatMap { chunk -> queries.selectInstalmentsByContracts(chunk, ::toInstalmentRecord).executeAsList() }
            .groupBy { it.contractId }

    /**
     * A row whose invoice states neither total is left out of the map — there is no amount to judge,
     * and a zero would be an assertion the invoice never made.
     */
    override fun invoiceTotalsForInstalments(instalmentIds: List<Long>): Map<Long, BigDecimal> =
        chunked(instalmentIds)
            .flatMap { chunk ->
                queries.selectInvoiceTotalsForInstalments(chunk).executeAsList().mapNotNull { row ->
                    (row.amount_due ?: row.tax_inclusive_total)?.let { row.id to toDecimal(it) }
                }
            }.toMap()

    override fun invoiceNumbersFor(invoiceIds: Collection<Long>): Map<Long, String> =
        chunked(invoiceIds)
            .flatMap { chunk -> queries.selectInvoiceNumbers(chunk) { id, number -> id to number }.executeAsList() }
            .toMap()

    override fun allocatedAmountsForInstalments(instalmentIds: List<Long>): Map<Long, List<BigDecimal>> {
        val amounts = mutableMapOf<Long, MutableList<BigDecimal>>()
        chunked(instalmentIds).forEach { chunk ->
            queries
                .selectAllocatedAmountsForInstalments(chunk) { instalmentId, amount -> instalmentId to amount }
                .executeAsList()
                .forEach { (instalmentId, amount) ->
                    if (instalmentId != null) amounts.getOrPut(instalmentId) { mutableListOf() }.add(toDecimal(amount))
                }
        }
        return amounts
    }

    override fun findInstalment(id: Long): ContractInstalmentRecord? = queries.selectInstalmentById(id, ::toInstalmentRecord).executeAsOneOrNull()

    override fun instalmentsByIds(ids: Collection<Long>): Map<Long, ContractInstalmentRecord> =
        chunked(ids)
            .flatMap { chunk -> queries.selectInstalmentsByIds(chunk, ::toInstalmentRecord).executeAsList() }
            .associateBy { it.id }

    override fun setInstalmentOpenAmount(
        id: Long,
        openAmount: BigDecimal?,
    ) {
        queries.setInstalmentOpenAmount(openAmount = toMoney(openAmount), id = id)
    }

    override fun supplierNamesFor(supplierIds: Collection<Long>): Map<Long, String> =
        chunked(supplierIds)
            .flatMap { chunk -> queries.selectSupplierNames(chunk) { id, name -> id to name }.executeAsList() }
            .toMap()

    override fun documentExists(id: Long): Boolean = queries.selectDocumentId(id).executeAsOneOrNull() != null

    /**
     * The unique key on `(contract_id, due_date)` ([CONTRACT_INSTALMENT_DUE_KEY]) is the real guarantee;
     * this check is what turns a duplicate into a quiet no-op rather than an exception that would abort the
     * whole run. Statements see the generator's own earlier inserts of the same transaction.
     */
    override fun createInstalmentIfAbsent(
        contractId: Long,
        dueDate: LocalDateTime,
        expectedAmount: BigDecimal?,
    ): ContractInstalmentRecord? {
        if (queries.countInstalmentAt(contractId, dueDate).executeAsOne() > 0) return null
        queries.insertInstalment(
            contractId = contractId,
            dueDate = dueDate,
            expectedAmount = toMoney(expectedAmount),
            createdAt = clock(),
        )
        return checkNotNull(queries.selectInstalmentById(engine.sql.lastInsertId(), ::toInstalmentRecord).executeAsOneOrNull()) {
            "Inserted contract instalment not found"
        }
    }

    private fun chunked(ids: Collection<Long>): List<List<Long>> = ids.distinct().chunked(IN_LIST_CHUNK)

    @Suppress("LongParameterList")
    private fun toContractRecord(
        id: Long,
        shopId: Long,
        supplierId: Long?,
        name: String,
        description: String?,
        expectedAmount: Decimal?,
        tolerancePct: Decimal?,
        toleranceAbs: Decimal?,
        interval: String,
        dueDay: Long,
        dueWeekday: Long?,
        startDate: LocalDateTime,
        endDate: LocalDateTime?,
        noticePeriodDays: Long?,
        expectsInvoice: Boolean,
        sepaMandateId: String?,
        defaultAccountNo: String?,
        defaultBuCode: String?,
        defaultCostCenter: String?,
        documentId: Long?,
        isActive: Boolean,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime?,
    ) = ContractRecord(
        id = id,
        shopId = shopId,
        supplierId = supplierId,
        name = name,
        description = description,
        expectedAmount = expectedAmount?.let(::toDecimal),
        tolerancePct = tolerancePct?.let(::toDecimal),
        toleranceAbs = toleranceAbs?.let(::toDecimal),
        interval = interval,
        dueDay = dueDay.toInt(),
        dueWeekday = dueWeekday?.toInt(),
        startDate = startDate,
        endDate = endDate,
        noticePeriodDays = noticePeriodDays?.toInt(),
        expectsInvoice = expectsInvoice,
        sepaMandateId = sepaMandateId,
        defaultAccountNo = defaultAccountNo,
        defaultBuCode = defaultBuCode,
        defaultCostCenter = defaultCostCenter,
        documentId = documentId,
        isActive = isActive,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    @Suppress("LongParameterList")
    private fun toInstalmentRecord(
        id: Long,
        contractId: Long,
        dueDate: LocalDateTime,
        expectedAmount: Decimal?,
        invoiceId: Long?,
        status: String,
        openAmount: Decimal?,
        createdAt: LocalDateTime,
    ) = ContractInstalmentRecord(
        id = id,
        contractId = contractId,
        dueDate = dueDate,
        expectedAmount = expectedAmount?.let(::toDecimal),
        invoiceId = invoiceId,
        status = status,
        openAmount = openAmount?.let(::toDecimal),
        createdAt = createdAt,
    )

    /** The one write conversion: [BigDecimal] to the engine's [Decimal]; the adapter sets the scale. */
    private fun toMoney(value: BigDecimal?): Decimal? = value?.let { Decimal.parse(it.toPlainString()) }

    /** The one read conversion: the stored [Decimal] (scale 4) to [BigDecimal], keeping the scale. */
    private fun toDecimal(value: Decimal): BigDecimal = BigDecimal(value.toPlainString())

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}
