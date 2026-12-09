package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.datev.Kontenrahmen
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.utils.datev.DatevAccountMappingDefaults
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceDatevExportService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.Snapshots
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The DATEV Debitoren (accountsReceivableLedger) ZIP, pinned whole: entry names in order, every XML
 * line, and each archived PDF's bytes.
 *
 * Characterises the export before it moves onto records (database work, commit, then IO). The data
 * is seeded with raw table inserts and the service comes from the running application's Koin, so the
 * move cannot change this file. Never re-record the snapshot to make a refactor pass: a diff here is
 * a change in what the accountant receives.
 *
 * The only normalised value is `document.xml`'s header `<date>`, which `DatevArDocumentGenerator`
 * stamps with the wall clock.
 *
 * On TestDb since step 5 S4j: the same raw rows, written with the row builder (every column an Exposed client default
 * filled — `normalized_name`, `created_at` — is written with the value it produced), the settings through the
 * production `ConfigurationRepository`. The snapshot is not re-recorded.
 */
@Tag("testdb")
@DisplayName("DATEV AR export — golden bytes")
class DatevArGoldenTest {
    private companion object {
        const val SNAPSHOT = "datev-ar.snapshot.txt"
        const val START = "2026-08-01"
        const val END = "2026-08-31"
        val HEADER_DATE = Regex("<date>[^<]*</date>")
    }

    @Test
    fun `the AR export ZIP is identical to the recorded snapshot`() {
        val root = Files.createTempDirectory("datev-ar-golden").toFile()
        try {
            testDbApp(setupData = { it.seed.shop(shopName = "Laden Süd") }, overrides = listOf(storageAt(root))) { _, db ->
                db.seedDatevConfig()
                try {
                    db.assertGolden(root)
                } finally {
                    db.resetDatevConfig()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** Byte length, CR and LF counts and SHA-256 of [text] as UTF-8; the normalised header date keeps its length. */
    private fun fingerprint(text: String): String {
        val bytes = text.encodeToByteArray()
        val sha =
            MessageDigest
                .getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
        return "bytes=${bytes.size} cr=${text.count { it == '\r' }} lf=${text.count { it == '\n' }} sha256=$sha"
    }

    private fun unzip(bytes: ByteArray): List<Pair<String, ByteArray>> =
        ZipInputStream(bytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name to zip.readBytes() }.toList()
        }

    private fun TestDbScope.assertGolden(root: File) {
        val admin = seed.admin(employeeNumber = "ARG01", username = "ar_golden").id
        val pdfs = seedInvoices(root, admin)

        val bytes =
            runBlocking {
                GlobalContext.get().get<SalesInvoiceDatevExportService>().export(START, END, exportedBy = admin)
            }
        val entries = unzip(bytes)

        assertEquals(
            listOf(
                "document.xml",
                "Rechnungsdaten_AR_RG-2026-00001.xml",
                "Rechnungsdaten_AR_RG-2026-00002.xml",
                "Rechnungsdaten_AR_RG-2026-00003.xml",
                "Rechnungsdaten_AR_RG-2026-00004.xml",
                "Rechnungsdaten_AR_RG-2026-00005.xml",
                "Invoice_RG-2026-00001.pdf",
                "Invoice_RG-2026-00002.pdf",
                "Invoice_RG-2026-00003.pdf",
                "Invoice_RG-2026-00004.pdf",
                "Invoice_RG-2026-00005.pdf",
            ),
            entries.map { it.first },
            "entry names, in archive order",
        )
        for ((name, content) in entries.filter { it.first.endsWith(".pdf") }) {
            assertContentEquals(pdfs.getValue(name), content, "$name must be the archived file's bytes")
        }

        val lines =
            entries.filter { it.first.endsWith(".xml") }.flatMap { (name, content) ->
                val text = content.decodeToString().let { if (name == "document.xml") HEADER_DATE.replace(it, "<date><now></date>") else it }
                // The exact bytes, through the line list's blind spots: line endings, blank lines, a trailing newline.
                listOf("=== $name === ${fingerprint(text)}") + text.lines().filter { it.isNotBlank() }
            }
        Snapshots.assertMatches(SNAPSHOT, lines)
    }

    /**
     * Removes the three settings [seedDatevConfig] wrote and reloads the configuration. The
     * `ShopConfigurationManager` cache is a process singleton, so without this the Sammeldebitor
     * outlives this test's database and resolves a later class's "unresolvable" invoice.
     */
    private fun TestDbScope.resetDatevConfig() {
        val shopId = seed.firstShop().shopId
        listOf(ConfigKey.DATEV_XML_CONFIG, ConfigKey.DATEV_ACCOUNT_MAPPING, ConfigKey.DATEV_AR_SAMMELDEBITOR).forEach { seed.deleteSetting(shopId, it) }
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    /** The document storage root, overridden for every consumer of the configuration binding. */
    private fun storageAt(root: File): Module {
        val storage =
            object : IShopConfigurationManager by ShopConfigurationManager {
                override suspend fun getDocumentStoragePath(): String = root.absolutePath
            }
        return module { single<IShopConfigurationManager> { storage } }
    }

    /** Berater-/Mandantennummer, the SKR03 mapping and a Sammeldebitor. */
    private fun TestDbScope.seedDatevConfig() {
        run {
            val shopId = seed.firstShop().shopId

            fun setting(
                key: ConfigKey,
                value: kotlinx.serialization.json.JsonElement,
            ) = seed.setting(shopId, key, value, "test")
            setting(
                ConfigKey.DATEV_XML_CONFIG,
                buildJsonObject {
                    put("enabled", true)
                    put("consultantNumber", "12345")
                    put("clientNumber", "67890")
                },
            )
            val mapping = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR03, nonCashPaymentTypes = emptyList())
            setting(ConfigKey.DATEV_ACCOUNT_MAPPING, Json.encodeToJsonElement(mapping).jsonObject)
            setting(ConfigKey.DATEV_AR_SAMMELDEBITOR, JsonPrimitive("10000"))
        }
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    /** One VAT row of a seeded invoice. */
    private data class Vat(
        val rate: String,
        val taxable: String,
        val vat: String,
    )

    /** What a seeded invoice header carries; everything else stays at its column default. */
    private data class Seed(
        val number: String?,
        val status: SalesInvoiceStatus,
        val issueDate: LocalDateTime,
        val vat: List<Vat>,
        val buyerName: String,
        val origin: RevenueOrigin = RevenueOrigin.STANDALONE,
        val typeCode: String = "380",
        val debtorId: Long? = null,
        val precedingId: Long? = null,
        val buyerCity: String? = null,
        val buyerVatId: String? = null,
        val dueDate: LocalDateTime? = null,
        val paymentReference: String? = null,
        val bookingText: String? = null,
    )

    /**
     * Five exported invoices (two debtors' worth of Personenkonten, the Sammeldebitor, a two-rate
     * split, an umlaut, a cancelled original and its Gutschrift) plus three that must not appear:
     * a POS_SETTLED, a DRAFT and one issued after the period. Returns each archived PDF by file name.
     */
    private fun TestDbScope.seedInvoices(
        root: File,
        admin: UUID,
    ): Map<String, ByteArray> =
        run {
            val rows = seed.rows
            val shopId = seed.firstShop().shopId
            val partner =
                rows.insert(
                    "business_partner",
                    "shop_id" to shopId,
                    "name" to "Müller & Söhne GmbH",
                    "normalized_name" to "müller & söhne gmbh",
                    "created_at" to currentTimeStamp(),
                )
            val debtor = rows.insert("debtor", "shop_id" to shopId, "partner_id" to partner, "debtor_no" to "10010", "created_at" to currentTimeStamp())

            val pdfs = mutableMapOf<String, ByteArray>()

            fun document(number: String): Long {
                val name = "Invoice_$number.pdf"
                val bytes = "%PDF-1.4 fixed bytes for $number\n%%EOF\n".encodeToByteArray()
                File(root, "ar").mkdirs()
                File(root, "ar/$name").writeBytes(bytes)
                pdfs[name] = bytes
                return rows.insert(
                    "documents",
                    "filename" to name,
                    "file_type" to "OUTGOING_INVOICE",
                    "file_path" to "ar/$name",
                    "file_size" to bytes.size.toLong(),
                    "uploaded_at" to LocalDateTime(2026, 8, 1, 9, 0),
                    "uploaded_by" to admin,
                    "content_hash" to "0".repeat(64),
                )
            }

            fun invoice(seed: Seed): Long {
                val net = seed.vat.fold(BigDecimal.ZERO) { acc, row -> acc + BigDecimal(row.taxable) }
                val tax = seed.vat.fold(BigDecimal.ZERO) { acc, row -> acc + BigDecimal(row.vat) }
                val gross = net + tax
                val documentId = seed.number?.takeIf { seed.status != SalesInvoiceStatus.DRAFT }?.let { document(it) }
                val id =
                    rows.insert(
                        "sales_invoice",
                        "shop_id" to shopId,
                        "invoice_number" to seed.number,
                        "status" to seed.status,
                        "revenue_origin" to seed.origin,
                        "invoice_type_code" to seed.typeCode,
                        "preceding_sales_invoice_id" to seed.precedingId,
                        "debtor_id" to seed.debtorId,
                        "buyer_name" to seed.buyerName,
                        "buyer_city" to seed.buyerCity,
                        "buyer_vat_id" to seed.buyerVatId,
                        "issue_date" to seed.issueDate,
                        "service_date" to LocalDateTime(2026, 7, 31, 0, 0),
                        "due_date" to seed.dueDate,
                        "line_net_total" to net,
                        "tax_exclusive_total" to net,
                        "tax_total" to tax,
                        "tax_inclusive_total" to gross,
                        "amount_due" to gross,
                        "open_amount" to gross,
                        "payment_reference" to seed.paymentReference,
                        "document_id" to documentId,
                        "created_at" to currentTimeStamp(),
                    )
                for (row in seed.vat) {
                    rows.insert(
                        "sales_invoice_vat_breakdown",
                        "sales_invoice_id" to id,
                        "vat_category_code" to "S",
                        "vat_rate" to BigDecimal(row.rate),
                        "taxable_amount" to BigDecimal(row.taxable),
                        "vat_amount" to BigDecimal(row.vat),
                    )
                }
                if (seed.bookingText != null) {
                    rows.insert("sales_invoice_booking", "sales_invoice_id" to id, "booking_text" to seed.bookingText)
                }
                return id
            }

            fun aug(day: Int) = LocalDateTime(2026, 8, day, 10, 0)

            invoice(
                Seed(
                    number = "RG-2026-00001",
                    status = SalesInvoiceStatus.ISSUED,
                    issueDate = aug(3),
                    vat = listOf(Vat("19.00", "100.0000", "19.0000")),
                    buyerName = "Müller & Söhne GmbH",
                    debtorId = debtor,
                    buyerCity = "Köln",
                    buyerVatId = "DE123456789",
                    dueDate = LocalDateTime(2026, 8, 17, 0, 0),
                    paymentReference = "RG-2026-00001",
                    bookingText = "Beratung Juli",
                ),
            )
            // Number order (00001…00005), id order (00001, 00003, 00002, 00004, 00005) and issue-date
            // order (00001, 00004, 00003, 00002, 00005) all differ, so the archive order shows which
            // key the selection sorts by: today it is the invoice number.
            invoice(
                Seed(
                    number = "RG-2026-00003",
                    status = SalesInvoiceStatus.ISSUED,
                    issueDate = aug(7),
                    vat = listOf(Vat("7.00", "12.3456", "0.8642")),
                    buyerName = "Müller & Söhne GmbH",
                    debtorId = debtor,
                ),
            )
            invoice(
                Seed(
                    number = "RG-2026-00002",
                    status = SalesInvoiceStatus.ISSUED,
                    issueDate = aug(8),
                    vat = listOf(Vat("19.00", "200.0000", "38.0000"), Vat("7.00", "50.0000", "3.5000")),
                    buyerName = "Café Größenwahn",
                    buyerCity = "München",
                    paymentReference = "RG-2026-00002",
                ),
            )
            val original =
                invoice(
                    Seed(
                        number = "RG-2026-00004",
                        status = SalesInvoiceStatus.CANCELLED,
                        issueDate = aug(4),
                        vat = listOf(Vat("19.00", "80.0000", "15.2000")),
                        buyerName = "Kanzlei Nord",
                    ),
                )
            invoice(
                Seed(
                    number = "RG-2026-00005",
                    status = SalesInvoiceStatus.ISSUED,
                    issueDate = aug(11),
                    vat = listOf(Vat("19.00", "-80.0000", "-15.2000")),
                    buyerName = "Kanzlei Nord",
                    typeCode = "381",
                    precedingId = original,
                ),
            )
            // Excluded: a till-settled invoice, a draft, and one issued after the period.
            invoice(
                Seed(
                    number = "RG-2026-00006",
                    status = SalesInvoiceStatus.ISSUED,
                    issueDate = aug(12),
                    vat = listOf(Vat("19.00", "10.0000", "1.9000")),
                    buyerName = "Bar an der Kasse",
                    origin = RevenueOrigin.POS_SETTLED,
                ),
            )
            invoice(
                Seed(
                    number = null,
                    status = SalesInvoiceStatus.DRAFT,
                    issueDate = aug(13),
                    vat = listOf(Vat("19.00", "10.0000", "1.9000")),
                    buyerName = "Entwurf GmbH",
                ),
            )
            invoice(
                Seed(
                    number = "RG-2026-00007",
                    status = SalesInvoiceStatus.ISSUED,
                    issueDate = LocalDateTime(2026, 9, 1, 0, 0),
                    vat = listOf(Vat("19.00", "10.0000", "1.9000")),
                    buyerName = "September AG",
                ),
            )
            pdfs
        }
}
