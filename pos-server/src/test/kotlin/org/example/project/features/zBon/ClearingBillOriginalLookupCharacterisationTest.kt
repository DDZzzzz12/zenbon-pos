package org.example.project.features.zBon

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.dsfinvk.domain.service.DsfinvkExportService
import org.example.project.features.kassenbuch.domain.models.KassenbuchLineItemRecord
import org.example.project.features.zBon.domain.DrawerCashDerivation
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.billRecord
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.linesOf
import org.example.project.testutils.seed.closing.receivableTender
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.headersWhere
import org.example.project.testutils.seed.zbon.unknownDeviceTerminal
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Characterises the two fiscal reads of "the ORIGINAL bill behind a clearing bill's invoice" (B2-3
 * A8, F6) before they move from the accounting extension `Bill.clearsSalesInvoice` to the ecr port
 * `BillInvoiceLink`:
 *
 * - **DSFinV-K** (`DsfinvkExportServiceImpl`, header references): a clearing bill references the
 *   bill that opened the receivable with one `Transaktion` row; when the invoice names no bill, the
 *   clearing carries no reference row at all.
 * - **Drawer cash** (`DrawerCashDerivation.receivableTenderOf`, reached through the Z-Bon closing):
 *   the aggregate's `RECEIVABLE_SETTLEMENT` line names the tender that OPENED the receivable (the
 *   original's `createsReceivable` leg); with no original bill it names none.
 * - `DrawerCashDerivation.unbookedCashTakings` (cash count, Kassenminus guard) sums the clearing's
 *   cash whatever tender opened it.
 *
 * **Failure mode of a dangling invoice id.** The DSFinV-K path dereferenced the invoice with `!!`,
 * the drawer path with `?.`. A `bill.clears_sales_invoice_id` naming no `sales_invoice` row cannot
 * be stored: `fk_bill_clears_sales_invoice_id__id` (`ON DELETE RESTRICT`, `CrossAreaForeignKeyCatalog`)
 * rejects both the dangling write and the deletion of a cleared invoice — pinned by the last two
 * tests. Neither branch is therefore reachable from data the database accepts.
 *
 * Every service is resolved from the production Koin graph (`testDbApp`), so this file does not depend
 * on any constructor signature and stays unchanged across the port switch.
 */
@DisplayName("Clearing bill -> original bill lookup (DSFinV-K references, drawer cash tender)")
@Tag("testdb")
class ClearingBillOriginalLookupCharacterisationTest {
    private lateinit var db: TestDbScope

    // ---------------------------------------------------------------- DSFinV-K

    @Test
    fun `DSFinV-K - a clearing whose invoice has an original bill references that bill once`() =
        testDbApp(setupData = {
            db = it
            seed(invoiceHasOriginal = true, closed = true)
        }) { _, _ ->
            val zip = export()
            val (clearingId, originalId) = ids()
            val refs = readRows(zip, "references.csv").filter { it["BON_ID"] == "B-$clearingId" }
            assertEquals(1, refs.size, "one header reference to the original Vorgang, got $refs")
            assertEquals("Transaktion", refs.single()["REF_TYP"])
            assertEquals("B-$originalId", refs.single()["REF_BON_ID"])
            assertEquals("", refs.single()["POS_ZEILE"], "header-level reference")
            assertEquals("1", refs.single()["REF_Z_NR"], "the original's closing")
        }

    @Test
    fun `DSFinV-K - a clearing whose invoice has no original bill carries no reference row`() =
        testDbApp(setupData = {
            db = it
            seed(invoiceHasOriginal = false, closed = true)
        }) { _, _ ->
            val zip = export()
            val (clearingId, _) = ids()
            val refs = readRows(zip, "references.csv").filter { it["BON_ID"] == "B-$clearingId" }
            assertEquals(emptyList(), refs, "no original Vorgang, nothing to reference")
            val kopf = readRows(zip, "transactions.csv").single { it["BON_ID"] == "B-$clearingId" }
            assertEquals("23,00", kopf["UMS_BRUTTO"], "the clearing itself is still exported")
        }

    // ---------------------------------------------------------------- drawer cash

    @Test
    fun `drawer - the settlement line names the tender that opened the receivable`() =
        testDbApp(setupData = {
            db = it
            seed(invoiceHasOriginal = true, closed = false)
        }) { client, _ ->
            assertDrawerBefore(expected = "123.00")
            closeDay(client)
            run {
                val line = settlementLine()
                val onAccount = db.seed.paymentTypeByName(RECEIVABLE_TENDER)
                assertEquals(onAccount.id, line.paymentTypeId)
                assertEquals("TE:Forderungsausgleich (bar): $RECEIVABLE_TENDER", line.belegtext)
                assertEquals(0, BigDecimal("23.00").compareTo(line.vorzBetrag))
            }
        }

    @Test
    fun `drawer - with no original bill the settlement line names no tender`() =
        testDbApp(setupData = {
            db = it
            seed(invoiceHasOriginal = false, closed = false)
        }) { client, _ ->
            assertDrawerBefore(expected = "123.00")
            closeDay(client)
            run {
                val line = settlementLine()
                assertNull(line.paymentTypeId, "no original, no opening tender")
                assertEquals("TE:Forderungsausgleich (bar)", line.belegtext)
                assertEquals(0, BigDecimal("23.00").compareTo(line.vorzBetrag))
            }
        }

    // ---------------------------------------------------------------- dangling id

    @Test
    fun `a clearing bill cannot name an invoice that does not exist`() =
        testDbApp(setupData = {
            db = it
            seed(invoiceHasOriginal = true, closed = false)
        }) { _, _ ->
            val (clearingId, _) = ids()
            val refused =
                assertFails("fk_bill_clears_sales_invoice_id__id must reject a dangling id") {
                    db.seed.rows.update("bill", mapOf("clears_sales_invoice_id" to 987_654_321L), mapOf("id" to clearingId))
                }
            assertRefusedBy(refused, "fk_bill_clears_sales_invoice_id__id")
        }

    @Test
    fun `an invoice a clearing bill settles cannot be deleted`() =
        testDbApp(setupData = {
            db = it
            seed(invoiceHasOriginal = true, closed = false)
        }) { _, _ ->
            val (clearingId, _) = ids()
            val invoiceId = db.seed.billRecord(clearingId).clearsSalesInvoiceId!!
            val refused =
                assertFails("ON DELETE RESTRICT must keep the cleared invoice") {
                    db.seed.rows.delete("sales_invoice", mapOf("id" to invoiceId))
                }
            assertRefusedBy(refused, "fk_bill_clears_sales_invoice_id__id")
            assertNotNull(db.seed.billRecord(clearingId).clearsSalesInvoiceId)
        }

    // ---------------------------------------------------------------- helpers

    /** [refused] was thrown by the database for [constraint] (somewhere in its cause chain), not for another reason. */
    private fun assertRefusedBy(
        refused: Throwable,
        constraint: String,
    ) {
        val messages = generateSequence(refused) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { constraint in it }, "refused for another reason: $messages")
    }

    private fun export(): ByteArray =
        runBlocking {
            GlobalContext
                .get()
                .get<DsfinvkExportService>()
                .generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
        }

    private suspend fun closeDay(client: HttpClient) {
        val token = TestAuthHelper.loginAsAdmin(client)
        val response = client.post("/api/z-bon") { bearerAuth(token) }
        assertEquals(HttpStatusCode.Created, response.status, "body: ${response.bodyAsText()}")
    }

    /** 100.00 cash sale + 23.00 opened auf Rechnung (non-cash) + 23.00 cash clearing = 123.00 in the drawer. */
    private fun assertDrawerBefore(expected: String) {
        val drawer = GlobalContext.get().get<DrawerCashDerivation>()
        assertEquals(0, BigDecimal(expected).compareTo(db.seed.read { drawer.unbookedCashTakings() }), "unbooked cash takings")
    }

    private fun settlementLine(): KassenbuchLineItemRecord {
        val entry =
            assertNotNull(
                db.headersWhere("is_zbon_aggregate = TRUE").maxByOrNull { it.id },
                "the Z-Bon should have booked its aggregate cash entry",
            )
        return db.seed.linesOf(entry.id).single { it.kind == KassenbuchLineKind.RECEIVABLE_SETTLEMENT }
    }

    private fun billId(number: String): Long = db.sql.long("SELECT id FROM bill WHERE bill_number = ?", number)

    private fun ids(): Pair<Long, Long> = billId("CBO-CLR") to billId("CBO-OPEN")

    /**
     * One 100.00 cash sale, one 23.00 sale opened under the non-cash `createsReceivable` tender
     * [RECEIVABLE_TENDER], an ISSUED receivable invoice (naming that original only when
     * [invoiceHasOriginal]) and a 23.00 cash clearing bill settling it. With [closed] every bill is
     * attributed to closing #1 (DSFinV-K exports by closing); otherwise the day is left open for the
     * Z-Bon under test.
     */
    private fun seed(
        invoiceHasOriginal: Boolean,
        closed: Boolean,
    ) {
        val seed = db.seed
        val rows = db.fiscalRows
        val admin = seed.admin().id
        val shop = seed.shop().shopId
        val vats = seed.defaultVatRates()
        val cash = seed.paymentType("Bar", isCash = true).id
        // The H2 test created the tender and then flagged it createsReceivable; it is created with the flag here.
        val onAccount = seed.receivableTender(RECEIVABLE_TENDER).id
        val tws = seed.tableWithSession("CBO1")
        val zBon = if (closed) rows.zBonFullDay(shop, admin, nummer = 1L) else null

        val now = currentTimeStamp()
        db.unknownDeviceTerminal()
        seed.completeAndFree(tws)

        @Suppress("LongParameterList")
        fun bill(
            number: String,
            amount: String,
            tender: Long,
            createsReceivable: Boolean,
            withVat: Boolean,
            clears: Long? = null,
        ): Long {
            val gross = BigDecimal(amount)
            val bill =
                rows.bill(
                    employeeId = admin,
                    tableSessionId = tws.sessionId,
                    billNumber = number,
                    billAmount = gross,
                    paidAmount = gross,
                    tips = BigDecimal.ZERO,
                    startTime = now,
                    endTime = now,
                    zBonId = zBon,
                    clearsSalesInvoiceId = clears,
                )
            if (withVat) {
                val net = gross.divide(BigDecimal("1.19"), 2, RoundingMode.HALF_UP)
                rows.billVatDetail(billId = bill, vatId = vats[0], netAmount = net, vatAmount = gross - net, totalAmount = gross)
            }
            rows.payment(
                billId = bill,
                paymentTypeId = tender,
                amount = gross,
                currency = "EUR",
                paymentStatus = PaymentStatus.COMPLETED,
                paymentTime = now,
                createsReceivable = createsReceivable,
            )
            return bill
        }

        bill("CBO-SALE", "100.00", cash, createsReceivable = false, withVat = true)
        val original = bill("CBO-OPEN", "23.00", onAccount, createsReceivable = true, withVat = true)

        val invoice =
            rows.salesInvoice(
                shopId = shop,
                revenueOrigin = RevenueOrigin.POS_RECEIVABLE,
                status = SalesInvoiceStatus.ISSUED,
                buyerName = "Catering Nord GmbH",
                issueDate = now,
                serviceDate = now,
                billId = if (invoiceHasOriginal) original else null,
            )

        bill("CBO-CLR", "23.00", cash, createsReceivable = false, withVat = false, clears = invoice)
    }

    private fun splitCsvLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> {
                    cur.append('"')
                    i++
                }
                c == '"' -> inQuotes = !inQuotes
                c == ';' && !inQuotes -> {
                    out.add(cur.toString())
                    cur.clear()
                }
                else -> cur.append(c)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }

    private fun readRows(
        zip: ByteArray,
        name: String,
    ): List<Map<String, String>> {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.substringAfterLast('/') == name) {
                    val lines =
                        zis
                            .readBytes()
                            .decodeToString()
                            .split("\r\n")
                            .filter { it.isNotBlank() }
                    if (lines.size < 2) return emptyList()
                    val header = splitCsvLine(lines.first())
                    return lines.drop(1).map { header.zip(splitCsvLine(it)).toMap() }
                }
                entry = zis.nextEntry
            }
        }
        error("$name not found in export zip")
    }

    private companion object {
        const val RECEIVABLE_TENDER = "Auf Rechnung"
    }
}
