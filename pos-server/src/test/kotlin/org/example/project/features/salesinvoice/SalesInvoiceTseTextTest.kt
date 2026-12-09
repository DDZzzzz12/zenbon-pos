package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.invoicing.appSalesInvoiceService
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.salesInvoices
import org.example.project.testutils.seed.invoicing.settledBillForInvoicing
import org.example.project.testutils.seed.invoicing.updateSalesInvoice
import org.example.project.utils.builder.tse.toTseQrCodeContent
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An A4 invoice from a bill carries the bill's TSE data as readable text — the same values its
 * receipt printed (AEAO zu § 146a AO Nr. 2.4.4): TANR, Start/Ende in UTC, Signaturzähler, TSE and
 * till serial numbers and the full Prüfwert. It used to print only the serial (raw, not hex), the
 * TANR and the counter.
 *
 * The till serial (ClientID) has no column on `sales_invoice`; it is frozen in
 * `tse_qr_code_payload`, which until now no code path ever wrote.
 *
 * On TestDb since step 5 S4j: the bill's TSE transaction is completed with a row update (as the entity setters did),
 * the receipt QR is read through the production `TseTransactionRepositoryImpl`, the archive goes to a temp directory.
 */
@Tag("testdb")
class SalesInvoiceTseTextTest {
    private val buyer = InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    private val serialBytes = ByteArray(32) { (it * 5 + 2).toByte() }
    private val serialHex = serialBytes.joinToString("") { "%02X".format(it) }
    private val signature =
        java.util.Base64
            .getEncoder()
            .encodeToString(ByteArray(96) { (it * 7 + 1).toByte() })

    private var cachedIssuer: java.util.UUID? = null

    private lateinit var db: TestDbScope

    private fun service() = appSalesInvoiceService()

    private fun issuer(): java.util.UUID =
        cachedIssuer ?: db.seed
            .admin(employeeNumber = "ISS_TSE", username = "issuer_tse")
            .id
            .also { cachedIssuer = it }

    /** The fixture bill, its TSE transaction completed to everything a receipt prints. */
    private fun TestDbScope.settledSignedBill(mode: TseMode) {
        val bill = seed.settledBillForInvoicing()
        seed.rows.update(
            "tse_transaction",
            mapOf(
                "tse_serial_number" to
                    java.util.Base64
                        .getEncoder()
                        .encodeToString(serialBytes),
                "process_data_hash" to "Beleg^28.30_0.00_0.00_0.00_0.00^28.30:Bar",
                "public_key" to "cHVi",
                "client_id" to "TERM-INV",
                "signature" to signature,
                "tse_mode" to mode,
            ),
            mapOf("id" to bill.tseTransactionId),
        )
    }

    private fun scenario(
        mode: TseMode,
        block: () -> Unit,
    ) = invoicingTestApp(setupData = { it.settledSignedBill(mode) }) { _, scope ->
        db = scope
        block()
    }

    private fun billId(): Long = db.sql.long("SELECT min(id) FROM bill")

    private fun billQr(): String? {
        val txId = db.sql.long("SELECT tse_transaction_id FROM bill WHERE id = ?", billId())
        return db.seed.read { TseTransactionRepositoryImpl(db.engine).findById(txId)!! }.toTseQrCodeContent()
    }

    private fun textOf(bytes: ByteArray): List<String> =
        Loader
            .loadPDF(bytes)
            .use { PDFTextStripper().getText(it) }
            .lines()
            .map { it.trim() }

    private fun issueAndRead(beforeIssue: (Long) -> Unit = {}): Pair<Long, List<String>> {
        val svc = service()
        val draftId = runBlocking { svc.createFromBill(billId(), buyer, null) }.id
        beforeIssue(draftId)
        runBlocking { svc.issue(draftId, issuer()) }
        return draftId to textOf(runBlocking { svc.reprint(draftId) })
    }

    @Test
    fun `a from-bill invoice prints the full TSE data, equal to the receipt's QR`() {
        scenario(TseMode.NORMAL) {
            val (draftId, lines) = issueAndRead()
            val text = lines.joinToString("\n")
            val qr = assertNotNull(billQr()).split(";")

            assertEquals(billQr(), db.salesInvoices.findById(draftId)!!.tseQrCodePayload, "the payload is frozen at creation")
            listOf(
                "TSE-Transaktion: ${qr[4]}",
                "Start (UTC): ${qr[6]}",
                "Ende (UTC): ${qr[7]}",
                "Signaturzähler: ${qr[5]}",
                "Kassen-Seriennr.: TERM-INV",
            ).forEach { assertTrue(it in lines, "missing \"$it\":\n$text") }

            val serialAt = lines.indexOf("TSE-Seriennr.:")
            assertEquals(serialHex, lines[serialAt + 1] + lines[serialAt + 2], "hex, as DSFinV-K TSE_SERIAL:\n$text")
            val sigAt = lines.indexOf("Signatur:")
            assertEquals(signature, lines.subList(sigAt + 1, sigAt + 4).joinToString(""), "Prüfwert untruncated:\n$text")
            assertFalse("Ausfall" in text, text)
        }
    }

    @Test
    fun `a SIMULATION-signed bill's invoice prints the Ausfall line, never the fabricated values`() {
        scenario(TseMode.SIMULATION) {
            val (draftId, lines) = issueAndRead()
            val text = lines.joinToString("\n")

            assertNull(db.salesInvoices.findById(draftId)!!.tseQrCodePayload)
            assertTrue("Ausfall" in text, text)
            assertFalse("Signatur:" in lines, text)
            assertFalse(signature.take(30) in text.replace("\n", ""), "the SIM signature must not be printed:\n$text")
            assertFalse("TSE-Transaktion" in text, text)
        }
    }

    @Test
    fun `a draft created without the payload gets it at issue from the same transaction`() {
        scenario(TseMode.NORMAL) {
            val (draftId, lines) =
                issueAndRead { id -> db.seed.updateSalesInvoice(id, "tse_qr_code_payload" to null) }

            assertEquals(billQr(), db.salesInvoices.findById(draftId)!!.tseQrCodePayload)
            assertTrue("Kassen-Seriennr.: TERM-INV" in lines, lines.joinToString("\n"))
        }
    }

    @Test
    fun `negative control - the backfill refuses a transaction whose TANR differs from the snapshot`() {
        scenario(TseMode.NORMAL) {
            val (draftId, lines) =
                issueAndRead { id ->
                    // tse_transaction_number 1: no longer the bill's TANR 4711
                    db.seed.updateSalesInvoice(id, "tse_qr_code_payload" to null, "tse_transaction_number" to 1L)
                }

            assertNull(db.salesInvoices.findById(draftId)!!.tseQrCodePayload)
            assertFalse("Kassen-Seriennr.: TERM-INV" in lines, "two transactions must never be mixed in one block")
        }
    }
}
