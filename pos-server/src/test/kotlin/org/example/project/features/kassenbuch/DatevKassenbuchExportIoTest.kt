package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.datev.Kontenrahmen
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.utils.datev.DatevAccountMappingDefaults
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.service.DatevBuchungsstapelBelegeExportServiceImpl
import org.example.project.features.kassenbuch.data.service.DatevBuchungsstapelExportServiceImpl
import org.example.project.features.kassenbuch.data.service.DatevXmlExportServiceImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchBelegResolver
import org.example.project.features.kassenbuch.data.service.KassenbuchExportSource
import org.example.project.features.kassenbuch.domain.service.TransientExportResult
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.kassenbuchExportSource
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.nio.file.Files
import java.sql.SQLException
import java.util.Collections
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The three DATEV Kassenbuch exports read their entries in one snapshot transaction and do their file and PDF work
 * after it (lead ruling 3 of the slice-3 plan):
 * - no transaction is open when the document storage path is resolved or when a Z-Bon PDF is rendered. The Z-Bon
 *   render runs in the same per-entry pass that reads the linked files, so a transaction around that pass is caught.
 *   The linked-file read itself is a plain `java.io.File` call with no seam, so a transaction wrapped around only
 *   that read would not be observed here;
 * - a missing linked file and a failing non-SQL Z-Bon render are skipped, the export completing without them;
 * - a Z-Bon render failing with an `SQLException` fails the export, as it did on PostgreSQL inside the old
 *   transaction, and writes no export log row;
 * - a cancellation while the PDFs are collected ends the export with a [CancellationException];
 * - the snapshot's batched supplier invoice numbers equal the per-document lookup the XML ledger made before.
 *
 * The period 15.04.2026 holds three entries: one linking an invoice PDF on disk, one linking a PDF missing from disk,
 * and the Z-Bon aggregate of Z-Bon 7, whose PDF the fake [ZBonService] renders (or fails to).
 */
@DisplayName("DATEV Kassenbuch exports — one snapshot transaction, PDFs and files after it")
@Tag("testdb")
class DatevKassenbuchExportIoTest {
    private lateinit var db: TestDbScope

    private val storage: File = Files.createTempDirectory("kb-export-io").toFile()
    private val storagePathReads: MutableList<Any?> = Collections.synchronizedList(mutableListOf())

    /** The production configuration, except that the document storage root is [storage] and resolving it is observed. */
    private val config: IShopConfigurationManager =
        object : IShopConfigurationManager by ShopConfigurationManager {
            override suspend fun getDocumentStoragePath(): String {
                storagePathReads += openTransaction()
                return storage.path
            }
        }

    /** A [ZBonService] whose PDF rendering is [render]; it records the transaction each call ran in. */
    private inner class FakeZBon(
        private val render: suspend (Long) -> ByteArray,
    ) : ZBonService by unused() {
        val transactionsAtRender: MutableList<Any?> = Collections.synchronizedList(mutableListOf())

        override suspend fun getZBonPdfBytes(zbonId: Long): ByteArray {
            transactionsAtRender += openTransaction()
            return render(zbonId)
        }
    }

    private enum class Export { XML, BUCHUNGSSTAPEL, BELEGE }

    /** A marker when a transaction of the test's engine is open on this thread, else null (the H2 test recorded Exposed's). */
    private fun openTransaction(): Any? = if (db.engine.transactor.isInTransaction()) "open transaction" else null

    private suspend fun run(
        export: Export,
        zBon: ZBonService,
    ): TransientExportResult {
        val koin = GlobalContext.get()
        val source = koin.get<KassenbuchExportSource>()
        return when (export) {
            Export.XML ->
                DatevXmlExportServiceImpl(source, zBon, config, koin.get(), koin.get())
                    .exportTransient(DAY, DAY, UUID.randomUUID())
            Export.BUCHUNGSSTAPEL ->
                DatevBuchungsstapelExportServiceImpl(source, config, koin.get(), koin.get())
                    .exportTransient(DAY, DAY, UUID.randomUUID())
            Export.BELEGE ->
                DatevBuchungsstapelBelegeExportServiceImpl(source, config, koin.get(), KassenbuchBelegResolver(zBon), koin.get())
                    .exportTransient(DAY, DAY, UUID.randomUUID(), cashBookIds = null)
        }
    }

    @Test
    fun `no transaction is open while the storage path is resolved and the PDF pass renders a Z-Bon`() =
        testDbApp(setupData = {
            db = it
            seedPeriod()
        }) { _, _ ->
            for (export in Export.entries) {
                storagePathReads.clear()
                val zBon = FakeZBon { "%PDF-zbon".toByteArray() }
                val result = run(export, zBon)
                assertTrue(result.bytes.isNotEmpty(), "$export")

                if (export == Export.BUCHUNGSSTAPEL) {
                    assertEquals(emptyList(), storagePathReads.toList(), "the plain CSV reads no PDF")
                    assertEquals(emptyList(), zBon.transactionsAtRender.toList(), "the plain CSV renders no Z-Bon")
                    continue
                }
                assertEquals(listOf<Any?>(null), storagePathReads.toList(), "$export: the document storage path is resolved with no transaction")
                assertEquals(
                    listOf<Any?>(null),
                    zBon.transactionsAtRender.toList(),
                    "$export: the PDF pass (linked files, then the Z-Bon render) runs with no transaction",
                )
                val names = zipEntryNames(result.bytes)
                assertTrue(names.any { it.endsWith(PRESENT) }, "$export: the linked PDF on disk is attached: $names")
                assertTrue(names.any { it.endsWith("ZBon_Nr7_2026-04-15.pdf") }, "$export: the Z-Bon PDF is attached: $names")
            }
        }

    @Test
    fun `a missing linked PDF and a failing non-SQL Z-Bon render are skipped with the export completing`() =
        testDbApp(setupData = {
            db = it
            seedPeriod()
        }) { _, _ ->
            for (export in listOf(Export.XML, Export.BELEGE)) {
                val zBon = FakeZBon { error("the PDF renderer is broken") }
                val result = run(export, zBon)

                val names = zipEntryNames(result.bytes)
                assertTrue(names.any { it.endsWith(PRESENT) }, "$export: the PDF on disk is still attached: $names")
                assertTrue(names.none { it.endsWith(MISSING) }, "$export: the missing PDF is skipped: $names")
                assertTrue(names.none { it.contains("ZBon_Nr7") }, "$export: the failed Z-Bon PDF is skipped: $names")
                assertEquals(1, zBon.transactionsAtRender.size, "$export: the render was attempted once")
            }
        }

    @Test
    fun `a SQLException during Z-Bon regeneration fails the export`() =
        testDbApp(setupData = {
            db = it
            seedPeriod()
        }) { _, _ ->
            for (export in listOf(Export.XML, Export.BELEGE)) {
                val logRowsBefore = exportLogRows()
                val zBon = FakeZBon { throw IllegalStateException("render failed", SQLException("connection lost")) }

                val failure = assertFailsWith<IllegalStateException>("$export") { run(export, zBon) }

                // Coroutine stack-trace recovery may wrap the thrown exception in a copy, so the SQL cause is looked
                // for along the chain.
                val chain = generateSequence<Throwable>(failure) { it.cause }.toList()
                assertTrue(chain.any { it is SQLException && it.message == "connection lost" }, "$export: the SQL failure surfaces: $chain")
                assertEquals(logRowsBefore, exportLogRows(), "$export: a failed export records no log row")
            }
        }

    @Test
    fun `a request cancelled during PDF collection ends with CancellationException`() =
        testDbApp(setupData = {
            db = it
            seedPeriod()
        }) { _, _ ->
            for (export in listOf(Export.XML, Export.BELEGE)) {
                val logRowsBefore = exportLogRows()
                val zBon = FakeZBon { throw CancellationException("the request was cancelled") }

                assertFailsWith<CancellationException>("$export") { run(export, zBon) }

                assertEquals(logRowsBefore, exportLogRows(), "$export: a cancelled export records no log row")
            }
        }

    /**
     * One batched read per kind for the whole period must name, for every entry, exactly the supplier number the XML
     * ledger looked up per document before: the normalized invoice's, else the frozen legacy row's; nothing for a
     * linked document that is not an INVOICE, or for an entry that links none.
     */
    @Test
    fun `the snapshot's supplier invoice numbers equal the per-document lookup`() {
        db = TestDbScope.open()
        try {
            val shopId = seedSupplierNumberCases()
            db.seed.read {
                val source = db.seed.kassenbuchExportSource()
                val views = source.viewsOfShop(shopId, DAY, DAY, null)
                assertEquals(6, views.size, "fixture: six entries in the period")

                val batched = source.entriesOf(views)
                val single = views.map { source.entriesOf(listOf(it)).single() }
                assertEquals(single, batched, "batch = single, entry by entry")

                val invoices = db.seed.repository<InvoiceRecordRepository>()
                val documents = db.seed.repository<DocumentRecordRepository>()
                val perDocument =
                    batched.map { entry ->
                        entry.linkedDocument?.takeIf { it.fileType == "INVOICE" }?.let { document ->
                            invoices.firstBySourceDocument(document.id)?.header?.invoiceNumber
                                ?: documents.legacyInvoiceMetadataFor(listOf(document.id))[document.id]?.invoiceNumber
                        }
                    }
                assertEquals(perDocument, batched.map { it.supplierInvoiceNumber })
                assertEquals(
                    setOf("RE-NORMALIZED", "ALT-LEGACY", "RE-BOTH", null),
                    batched.map { it.supplierInvoiceNumber }.toSet(),
                    "fixture: every rung is exercised",
                )
            }
        } finally {
            db.close()
        }
    }

    private fun exportLogRows(): Long = db.sql.long("SELECT count(*) FROM datev_export_log")

    private fun zipEntryNames(bytes: ByteArray): List<String> =
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name }.toList()
        }

    /** Shop, admin, DATEV configuration and mapping, then the three entries of 15.04.2026 and the PDF on disk. */
    private fun seedPeriod() {
        val shop = db.seed.shop()
        val admin = db.seed.admin()
        seedDatevConfig(shop.shopId)
        val zBon = db.fiscalRows.zBonOver(shop.shopId, admin.id, LocalDateTime(2026, 4, 15, 8, 0), LocalDateTime(2026, 4, 15, 22, 0), nummer = 7)
        File(storage, "belege").mkdirs()
        File(storage, "belege/$PRESENT").writeBytes("%PDF-present".toByteArray())
        val documents = ClosingDocuments(db.seed)
        val present = documents.document(PRESENT, "INVOICE", "belege/$PRESENT", admin)
        val missing = documents.document(MISSING, "INVOICE", "belege/$MISSING", admin)
        entry(shop, admin, "2026-04-0001", "-11.90", at = LocalDateTime(2026, 4, 15, 10, 0), documentId = present)
        entry(shop, admin, "2026-04-0002", "-5.00", at = LocalDateTime(2026, 4, 15, 11, 0), documentId = missing)
        entry(
            shop,
            admin,
            "2026-04-0003",
            "100.00",
            at = LocalDateTime(2026, 4, 15, 22, 0),
            type = KassenbuchEntryType.CASH_SALE,
            zBonId = zBon,
        )
    }

    /** Six entries on 15.04.2026 covering every supplier-number rung; returns the shop id. */
    private fun seedSupplierNumberCases(): Long {
        val shop = db.seed.shop()
        val admin = db.seed.admin()
        val documents = ClosingDocuments(db.seed)
        val normalized = documents.document("normalized.pdf", "INVOICE", "/nonexistent/normalized.pdf", admin)
        documents.createInvoice(sourceDocumentId = normalized, invoiceNumber = "RE-NORMALIZED", taxInclusiveTotal = BigDecimal("11.90"))
        val legacy = documents.document("legacy.pdf", "INVOICE", "/nonexistent/legacy.pdf", admin)
        documents.updateInvoiceMetadata(documentId = legacy, invoiceNumber = "ALT-LEGACY")
        val both = documents.document("both.pdf", "INVOICE", "/nonexistent/both.pdf", admin)
        documents.updateInvoiceMetadata(documentId = both, invoiceNumber = "ALT-BOTH")
        documents.createInvoice(sourceDocumentId = both, invoiceNumber = "RE-BOTH", taxInclusiveTotal = BigDecimal("11.90"))
        val receipt = documents.document("receipt.pdf", "RECEIPT", "/nonexistent/receipt.pdf", admin)
        documents.createInvoice(sourceDocumentId = receipt, invoiceNumber = "NOT-AN-INVOICE-DOCUMENT", taxInclusiveTotal = BigDecimal("1.00"))
        val scan = documents.document("scan.pdf", "INVOICE", "/nonexistent/scan.pdf", admin)
        listOf(normalized, legacy, both, receipt, scan, null).forEachIndexed { i, documentId ->
            entry(shop, admin, "2026-04-%04d".format(i + 1), "-1.00", at = LocalDateTime(2026, 4, 15, 10, i), documentId = documentId)
        }
        return shop.shopId
    }

    private fun ClosingDocuments.document(
        filename: String,
        fileType: String,
        filePath: String,
        uploadedBy: EmployeeRecord,
    ): Long =
        create(
            filename = filename,
            fileType = fileType,
            filePath = filePath,
            fileSize = 12L,
            uploadedAt = currentTimeStamp(),
            uploadedBy = uploadedBy.id,
            contentHash = "hash-$filename-${System.nanoTime()}",
        ).id

    /** One signed single-line entry in the fiscal book, created at [at] (a shape no writer stores, so the row builder). */
    private fun entry(
        shop: ShopInfoRecord,
        employee: EmployeeRecord,
        belegNr: String,
        amount: String,
        at: LocalDateTime,
        type: KassenbuchEntryType = KassenbuchEntryType.CASH_EXPENSE,
        documentId: Long? = null,
        zBonId: Long? = null,
    ) {
        val header =
            db.fiscalRows.kassenbuchHeader(
                shopId = shop.shopId,
                cashBookId = db.seed.fiscalBook(shop.shopId).id,
                employeeId = employee.id,
                entryType = type,
                belegNr = belegNr,
                belegDatum = "15.04.2026",
                belegtext = "Beleg $belegNr",
                waehrung = "EUR",
                totalAmount = BigDecimal(amount).setScale(4),
                currentBalance = BigDecimal(amount).setScale(4),
                tseSigningStatus = TseSigningStatus.SIGNED,
                linkedDocumentId = documentId,
                isLocked = false,
                isZbonAggregate = zBonId != null,
                createdAt = at,
                zBonId = zBonId,
            )
        db.fiscalRows.kassenbuchLineItem(header, 0, BigDecimal(amount).setScale(2), BigDecimal(amount).setScale(4), ustSatz = "19")
    }

    private fun seedDatevConfig(shopId: Long) {
        run {
            val configJson =
                buildJsonObject {
                    put("enabled", true)
                    put("kassenName", "Kasse")
                    put("exportPath", "")
                    put("consultantNumber", "12345")
                    put("clientNumber", "67890")
                    put("datevExportCadence", "MONTHLY")
                }
            db.seed.setting(shopId, ConfigKey.DATEV_XML_CONFIG, configJson, "test")
            val mapping = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR03, nonCashPaymentTypes = emptyList())
            db.seed.setting(shopId, ConfigKey.DATEV_ACCOUNT_MAPPING, Json.encodeToJsonElement(mapping).jsonObject, "test")
        }
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    private companion object {
        const val DAY = "2026-04-15"
        const val PRESENT = "rechnung.pdf"
        const val MISSING = "fehlt.pdf"

        inline fun <reified T : Any> unused(): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
                error("${T::class.simpleName}.${method.name} must not be reached")
            } as T
    }
}
