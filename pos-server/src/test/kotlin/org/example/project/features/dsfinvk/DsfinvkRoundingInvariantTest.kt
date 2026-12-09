package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.util.zip.ZipInputStream
import kotlin.test.assertTrue

/**
 * Pins the DSFinV-K brutto=netto+ust rounding invariant (audit finding M1).
 *
 * Every emitted VAT triple (BRUTTO/NETTO/UST) is independently `setScale(2, HALF_UP)` at emit
 * time. Since NETTO and UST are each derived from BRUTTO via a scale-4 division
 * (`net = gross / (1+rate)`, `vat = gross - net`), an exact 4th-decimal tie (e.g. `net` ending in
 * `...X050`) rounds NETTO and UST up independently while BRUTTO — already a clean 2-decimal
 * amount — rounds to itself, so `NETTO + UST` can exceed `BRUTTO` by 0.01.
 *
 * Fixture: a custom 11.05% VAT rate (chosen so `10.00 / 1.1105` rounds to exactly `9.0050` at
 * scale 4) applied to a EUR 10.00 line, which triggers the drift in every division-based
 * producer (lines_vat, itemamounts, subitems, businesscases) simultaneously — before the fix:
 * NETTO 9.0050 -> 9.01, UST 0.9950 -> 1.00, sum 10.01 != BRUTTO 10.00. `transactions_vat.csv`
 * sources straight from a persisted `BillVatDetail`, seeded with the equivalent
 * 9.0050/0.9950/10.0000 triple to trigger the same drift there.
 */
@Tag("testdb")
@DisplayName("DSFinV-K export — brutto=netto+ust rounding invariant (M1)")
class DsfinvkRoundingInvariantTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `every emitted VAT row satisfies BRUTTO equals NETTO plus UST at scale 2`() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val tws = db.seed.tableSession("ROUND1")
        val category = db.seed.category("Rounding Cat")
        val product = db.seed.createProduct(category.id, "Rounding Product", "RND001")
        val now = currentTimeStamp()

        // Custom VAT rate chosen so that 10.00 / (1 + rate), rounded HALF_UP to scale 4,
        // lands exactly on an X.XY50 tie -> independent rounding of NETTO/UST drifts by 0.01
        // against BRUTTO.
        val vatDrift =
            db.seed.vat("DRIFT", "Drift", "0.1105")

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-ROUND-TEST",
            registeredAt = now,
            lastSeenAt = now,
        )

        val zBon =
            db.fiscal.zBon(
                shopId = shop.shopId,
                employeeId = admin.id,
                startTime = now,
                endTime = now,
                cancelledAmount = BigDecimal.ZERO,
                totalDiscounts = BigDecimal.ZERO,
                totalPosRevenue = BigDecimal.ZERO,
                adminTip = BigDecimal.ZERO,
                openingBalance = BigDecimal.ZERO,
                expenses = BigDecimal.ZERO,
                cashRevenue = BigDecimal.ZERO,
                closingBalance = BigDecimal.ZERO,
                createdAt = now,
                trainingRevenue = BigDecimal.ZERO,
                trainingBillCount = 0,
                refundAmount = BigDecimal.ZERO,
                stornoBillCount = 0,
                zbonNummer = 1L,
            )

        val session = tws.sessionId

        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "ROUND-A",
                billAmount = BigDecimal("9.00"),
                paidAmount = BigDecimal("9.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )

        // transactions_vat.csv (Bonkopf_USt) is sourced directly from BillVatDetail, not
        // re-derived from order items — seed the same drift triple explicitly.
        db.fiscal.billVatDetail(
            billId = bill,
            vatId = vatDrift,
            netAmount = BigDecimal("9.0050"),
            vatAmount = BigDecimal("0.9950"),
            totalAmount = BigDecimal("10.0000"),
        )

        // unitPrice=10.00 with a discount (finalPrice=9.00): lines_vat.POS_BRUTTO,
        // itemamounts.PF_BRUTTO (Basispreis) and businesscases.Z_UMS_BRUTTO all use the
        // undiscounted unitPrice (10.00) as the gross for this item, so the same
        // 11.05% rate reproduces the drift in each of those producers too.
        val item =
            db.fiscal.orderItem(
                sessionId = session,
                billId = bill,
                productId = product.id,
                unitPrice = BigDecimal("10.00"),
                finalPrice = BigDecimal("9.00"),
                discount = BigDecimal("0.90"),
                vatId = vatDrift,
                itemStatus = ItemStatus.PAID,
                takeAway = false,
            )

        // subitems.csv (ZI_BASISPREIS_*) inherits the parent item's VAT rate -> same drift.
        db.fiscal.itemExtra(
            orderItemId = item,
            productExtrasId = null,
            optionNameSnapshot = "Drift Extra",
            priceDeltaSnapshot = BigDecimal("10.0000"),
            groupNameSnapshot = "Add-ons",
            quantity = 1,
        )

        db.fiscal.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("9.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        val zip =
            runBlocking {
                service.generateExport(
                    DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"),
                )
            }

        val checks =
            listOf(
                Triple("businesscases.csv", "Z_UMS_BRUTTO", "Z_UMS_NETTO") to "Z_UST",
                Triple("transactions_vat.csv", "BON_BRUTTO", "BON_NETTO") to "BON_UST",
                Triple("lines_vat.csv", "POS_BRUTTO", "POS_NETTO") to "POS_UST",
                // itemamounts.csv is header-only since BPOS-8/H12 (separate-Rabatt-line form).
                Triple("subitems.csv", "ZI_BASISPREIS_BRUTTO", "ZI_BASISPREIS_NETTO") to "ZI_BASISPREIS_UST",
            )

        checks.forEach { (fileAndCols, ustCol) ->
            val (file, bruttoCol, nettoCol) = fileAndCols
            val csv = readZipEntry(zip, file)
            requireNotNull(csv) { "$file must be present in the export ZIP" }

            val rows = parseCsv(csv)
            assertTrue(rows.isNotEmpty(), "$file must have at least one data row for this fixture")

            rows.forEach { row ->
                val brutto = parseAmount(row[bruttoCol]!!)
                val netto = parseAmount(row[nettoCol]!!)
                val ust = parseAmount(row[ustCol]!!)
                val sum = netto + ust
                assertTrue(
                    brutto.compareTo(sum) == 0,
                    "$file: $bruttoCol ($brutto) must equal $nettoCol + $ustCol ($netto + $ust = $sum); row=$row",
                )
            }
        }
    }

    /**
     * Reads a single CSV entry (by exact filename) out of the export ZIP as text, or null.
     *
     * Matches on the exact basename (not a bare `endsWith` on the full entry name) — several
     * DSFinV-K filenames share a suffix (e.g. "datapayment.csv" ends with "payment.csv"), so a
     * naive suffix match can silently return the wrong file's content.
     */
    private fun readZipEntry(
        zip: ByteArray,
        name: String,
    ): String? {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.substringAfterLast('/') == name) return zis.readBytes().decodeToString()
                entry = zis.nextEntry
            }
        }
        return null
    }

    /** Parses a `;`-delimited, `"`-quoted DSFinV-K CSV into a list of header->value maps. */
    private fun parseCsv(csv: String): List<Map<String, String>> {
        val lines = csv.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()
        val header = splitCsvLine(lines.first())
        return lines.drop(1).map { line ->
            val fields = splitCsvLine(line)
            header.indices.associate { i -> header[i] to fields.getOrElse(i) { "" } }
        }
    }

    /** Quote-aware split of a `;`-delimited DSFinV-K CSV row. */
    private fun splitCsvLine(line: String): List<String> {
        val fields = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> inQuotes = !inQuotes
                c == ';' && !inQuotes -> {
                    fields.add(current.toString())
                    current.clear()
                }
                else -> current.append(c)
            }
            i++
        }
        fields.add(current.toString())
        return fields
    }

    /** Numeric DSFinV-K fields use a comma decimal separator. */
    private fun parseAmount(value: String): BigDecimal = BigDecimal(value.replace(",", "."))
}
