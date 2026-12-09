package org.example.project.testutils.seed

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.Transactor
import org.example.project.export.dsfinvk.model.TseTarFile
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.dsfinvk.data.service.DsfinvkBill
import org.example.project.features.dsfinvk.data.service.DsfinvkExportServiceImpl
import org.example.project.features.dsfinvk.data.service.DsfinvkKassenbuchEntry
import org.example.project.features.dsfinvk.data.service.DsfinvkPackageRows
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriod
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodReader
import org.example.project.features.dsfinvk.data.service.DsfinvkSources
import org.example.project.features.dsfinvk.data.service.TseTarAssembly
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.features.kassenbuch.domain.KassenbuchEntryDrafts
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.promotion.data.repository.PromotionRepositoryImpl
import org.example.project.features.salesinvoice.data.service.SalesInvoiceBillInvoiceLink
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.service.BillNumberLookup
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.tse.data.repository.TseExportArchiveRepositoryImpl
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.repository.TseExportArchiveRepository
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

// The DSFinV-K export, its readers and the fixtures its tests share, on a TestSeed's engine (step 5, S4b): the TestDb
// twins of `testutils/TestDsfinvkExportService.kt`, `KassenbuchViews.dsfinvkEntries`, `TestClosingRules.asRecord`,
// `TestKassenbuchEntries` and `TestData.createTableWithSession`, wired as `ServicesModule` wires them from the
// repositories `reposModuleOn { engine }` binds.

/** `ServicesModule`'s clearing-original port on this seed's engine. */
fun TestSeed.billInvoiceLink(): BillInvoiceLink {
    val bills = repository<BillRepository>()
    return SalesInvoiceBillInvoiceLink(repository<SalesInvoiceRecordRepository>(), BillNumberLookup { ids -> bills.numbersOf(ids) })
}

/** The export's sources on this seed's engine, with [invoices] as the clearing-original port and [archives] as the TSE archive register. */
fun TestSeed.dsfinvkSources(
    invoices: BillInvoiceLink = billInvoiceLink(),
    archives: TseExportArchiveRepository? = null,
): DsfinvkSources {
    val engine = repository<org.example.project.db.DatabaseEngine>()
    return DsfinvkSources(
        zBons = repository(),
        summaries = repository(),
        shops = repository(),
        config = repository(),
        bills = repository(),
        vatDetails = repository(),
        payments = repository(),
        paymentTypes = repository(),
        billPromotions = repository(),
        promotions = PromotionRepositoryImpl(engine, ::currentTimeStamp),
        orders = repository(),
        orderItems = repository(),
        cancellations = repository(),
        vouchers = repository(),
        redeems = repository(),
        sessions = repository(),
        tables = repository(),
        customers = repository(),
        products = repository(),
        productExtras = repository(),
        vats = repository(),
        employees = repository(),
        terminals = repository(),
        kassenbuch = repository(),
        books = repository(),
        tse = repository(),
        tseTransactions = repository(),
        lateSigning = repository(),
        archives = archives ?: TseExportArchiveRepositoryImpl(engine),
        invoices = invoices,
    )
}

/** The DSFinV-K export on this seed's engine and transactor; [packager] replaces the ZIP build for a test that observes it. */
fun TestSeed.dsfinvkExportService(
    tseAdminProvider: TseAdminProvider? = null,
    invoices: BillInvoiceLink = billInvoiceLink(),
    json: Json = testJson,
    tx: Transactor = repository(),
    archives: TseExportArchiveRepository? = null,
    tseTarAssembly: TseTarAssembly = TseTarAssembly(),
    packager: (DsfinvkPackageRows, List<TseTarFile>) -> ByteArray = DsfinvkPackageRows::zip,
): DsfinvkExportServiceImpl =
    DsfinvkExportServiceImpl.withPackager(
        json = json,
        sources = dsfinvkSources(invoices, archives),
        tx = tx,
        tseAdminProvider = tseAdminProvider,
        tseTarAssembly = tseTarAssembly,
        packager = packager,
    )

fun TestSeed.dsfinvkPeriodReader(invoices: BillInvoiceLink = billInvoiceLink()): DsfinvkPeriodReader = DsfinvkPeriodReader(dsfinvkSources(invoices))

/** The period of the closings created in [start] (inclusive) to [endExclusive] (exclusive), or null when there are none. */
fun TestSeed.dsfinvkPeriod(
    start: LocalDateTime,
    endExclusive: LocalDateTime,
): DsfinvkPeriod? =
    read {
        val reader = dsfinvkPeriodReader()
        val zBons = reader.closingsOnly(start, endExclusive)
        if (zBons.isEmpty()) null else reader.load(zBons)
    }

/** The export's period of exactly the closings [zBonIds], in this order. */
fun TestSeed.dsfinvkPeriodOf(zBonIds: List<Long>): DsfinvkPeriod = read { dsfinvkPeriodReader().load(zBonIds.map { zBonRecordIn(it) }) }

/** Closing [zBonId] as the export reads it. */
fun TestSeed.zBonRecord(zBonId: Long): ZBonRecord = read { zBonRecordIn(zBonId) }

/** Bills [billIds] as the DSFinV-K Bonkopf and tender producers take them, in this order. */
fun TestSeed.dsfinvkBills(billIds: List<Long>): List<DsfinvkBill> =
    read {
        val records = repository<BillRepository>().byIds(billIds).associateBy { it.id }
        val payments = repository<PaymentRepository>()
        val paymentTypes = repository<PaymentTypeRepository>().getAllPaymentTypes(includeInactive = true).associateBy { it.id }
        val byBill = payments.byBills(billIds)
        val refunds = payments.refundsOf(billIds)
        billIds.map { id -> DsfinvkBill.of(records.getValue(id), byBill, refunds, paymentTypes) }
    }

/** Bills [billIds] of [this] period as the line producers take them, in this order. */
fun DsfinvkPeriod.billsOf(billIds: List<Long>): List<DsfinvkBill> {
    val all = DsfinvkBill.of(this).associateBy { it.bill.id }
    return billIds.map { id -> all[id] ?: error("bill $id is not a bill of the period's closings") }
}

/** Kassenbuch entries [headerIds] as the DSFinV-K Kassenbuch producers take them (header, lines, book, corrected original). */
fun TestSeed.dsfinvkEntries(headerIds: List<Long>): List<DsfinvkKassenbuchEntry> =
    read {
        val records = repository<KassenbuchRecordRepository>()
        val headers = records.findHeaders(headerIds)
        val lines = records.linesOf(headerIds)
        val books = repository<CashBookRecordRepository>().findByIds(headers.values.map { it.cashBookId }.distinct())
        headerIds.map { id ->
            val header = headers.getValue(id)
            DsfinvkKassenbuchEntry(
                header = header,
                lines = lines[id].orEmpty(),
                cashBook = books.getValue(header.cashBookId),
                corrected = header.correctsHeaderId?.let { checkNotNull(records.findHeader(it)) { "no header $it" } },
            )
        }
    }

fun TestSeed.dsfinvkEntry(headerId: Long): DsfinvkKassenbuchEntry = dsfinvkEntries(listOf(headerId)).single()

/**
 * `TestKassenbuchEntries.createEntry`: one Kassenbuch entry of shop [shopId] by [employeeId] written through the
 * production `KassenbuchEntryWriter`, [status] PENDING unless given; its header id.
 */
fun TestSeed.kassenbuchEntry(
    shopId: Long,
    employeeId: UUID,
    headerData: KassenbuchDto.KassenbuchData,
    lineItemsData: List<KassenbuchDto.LineItemData>,
    status: TseSigningStatus = TseSigningStatus.PENDING,
): Long = write { repository<KassenbuchEntryWriter>().create(KassenbuchEntryDrafts.of(shopId, employeeId, headerData, lineItemsData, status)).id }

/** `TestKassenbuchEntries.getNextBelegNr`: the writer's next Beleg-Nr of [cashBookId] (the shop's fiscal book when null). */
fun TestSeed.nextBelegNr(
    shopId: Long,
    cashBookId: Long? = null,
): String = write { repository<KassenbuchEntryWriter>().nextBelegNr(cashBookId ?: repository<CashBookRecordRepository>().fiscalBookFor(shopId).id) }

/** `TestKassenbuchEntries.getCurrentBalance`: the balance of the last entry of book [cashBookId] (the fiscal book when null) in shop [shopId]. */
fun TestSeed.currentBalance(
    shopId: Long,
    cashBookId: Long? = null,
): BigDecimal =
    write {
        val book = cashBookId ?: repository<CashBookRecordRepository>().fiscalBookFor(shopId).id
        repository<KassenbuchRecordRepository>().currentBalance(shopId, book)
    }

/**
 * `TestData.createTableWithSession`: a cashier `tbl_<number>`, a FREE table, and an open session on it owned by the
 * cashier (training as the cashier is), the table OCCUPIED by it.
 */
fun TestSeed.tableSession(tableNumber: String = "T1"): SeededTableSession {
    val session = tableWithSession(tableNumber)
    val owner = read { repository<TableSessionRepository>().findById(session.sessionId) }?.employeeId ?: error("no session ${session.sessionId}")
    return SeededTableSession(session.tableId, session.sessionId, owner)
}

/** `RTable.startSession`: a new open session on table [tableId] owned by [employee] (training as they are), the table OCCUPIED by it; its id. */
fun TestSeed.startSession(
    tableId: Long,
    employee: org.example.project.features.employee.domain.models.EmployeeRecord,
): Long =
    write {
        val id = repository<TableSessionRepository>().open(tableId, employee.id, employee.trainingMode)
        check(repository<RTableRepository>().occupy(tableId, id)) { "table $tableId vanished" }
        id
    }

/** `TableSession.end`: completes session [sessionId] now with [note] (when given) and frees its table [tableId]. */
fun TestSeed.endSession(
    tableId: Long,
    sessionId: Long,
    note: String? = null,
) = write {
    repository<TableSessionRepository>().complete(sessionId, note)
    repository<RTableRepository>().reset(tableId)
}

/** Hands session [sessionId] to [employeeId] (the old fixtures' `session.employeeId = …`; no production path re-owns a session this way). */
fun TestSeed.setSessionOwner(
    sessionId: Long,
    employeeId: UUID,
) = check(rows.update("table_session", mapOf("employee_id" to employeeId), mapOf("table_session_id" to sessionId)) == 1L) { "no session $sessionId" }

/**
 * Stores setting [key] of shop [shopId] as the raw JSON text [json], bypassing `ConfigurationRepository.setSetting` and
 * its contributors: a stored value the repository would refuse or reshape (an undecodable config, a hand-edited backup).
 */
fun TestSeed.rawSetting(
    shopId: Long,
    key: org.example.project.features.setup.database.tables.ConfigKey,
    json: String,
) = write {
    repository<org.example.project.db.DatabaseEngine>().driver.execute(
        null,
        "INSERT INTO shop_configuration (shop_id, \"key\", \"value\") VALUES (?, ?, CAST(? AS jsonb))",
        3,
    ) {
        bindLong(0, shopId)
        bindString(1, key.key)
        bindString(2, json)
    }
}

/** Table [tableId]'s record (its status and current session). */
fun TestSeed.tableRecord(tableId: Long) = read { repository<RTableRepository>().findById(tableId) } ?: error("no table $tableId")

private fun TestSeed.zBonRecordIn(zBonId: Long): ZBonRecord = checkNotNull(repository<ZBonRecordRepository>().findById(zBonId)) { "closing $zBonId not found" }
