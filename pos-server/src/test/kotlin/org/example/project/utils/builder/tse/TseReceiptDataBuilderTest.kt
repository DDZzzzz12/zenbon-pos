package org.example.project.utils.builder.tse

import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.tse.TseReceiptDataDto
import org.example.project.features.salesinvoice.data.repository.SalesInvoiceRecordRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.firstShopOrNull
import org.example.project.testutils.seed.invoicing.issuedSalesInvoice
import org.example.project.testutils.seed.invoicing.updateSalesInvoice
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pins the concrete readable-TSE-data output of the two builders in TseReceiptDataBuilder.kt (the
 * bill's QR-data form and the from-bill sales invoice's snapshot form) before the invoice one moves
 * to its own file. Expected values are literals, not derived from the code under test.
 *
 * On TestDb since step 5 S4j: the invoice is a row (an ISSUED invoice with a chosen TSE snapshot), read back through the
 * production `SalesInvoiceRecordRepositoryImpl` on the test's engine.
 */
@Tag("testdb")
class TseReceiptDataBuilderTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() = db.close()

    private var counter = 1

    private val hexSerial = "0102030405060708090A0B0C0D0E0F101112131415161718191A1B1C1D1E1F20"
    private val payload = "V0;TERM-INV;Kassenbeleg-V1;Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar;4711;9131;x;y;ecdsa;sig;pk;serial"

    @Test
    fun `bill QR data is re-rendered as readable values`() {
        val qr =
            BillDto.TseQrCodeDataDto(
                kassenSeriennummer = "TERM-1",
                processType = "Kassenbeleg-V1",
                processData = "Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar",
                transactionNumber = 4711L,
                signatureCounter = 9131L,
                startTimeSeconds = 1_777_942_923L,
                logTimeSeconds = 1_777_942_924L,
                signatureAlgorithm = "ecdsa-plain-SHA384",
                signature = "SIGNATURE",
                publicKey = "cHVi",
                tseSerialNumber = hexSerial,
            )

        assertEquals(
            TseReceiptDataDto(
                transactionNumber = 4711L,
                startTime = "2026-05-05T01:02:03.000Z",
                endTime = "2026-05-05T01:02:04.000Z",
                signatureCounter = 9131L,
                tseSerialNumber = hexSerial,
                clientSerialNumber = "TERM-1",
                signature = "SIGNATURE",
            ),
            qr.toTseReceiptData(),
        )
    }

    private fun invoiceData(
        payloadValue: String? = payload,
        serial: String? = hexSerial,
        signatureValue: String? = "SIGNATURE",
    ): TseReceiptDataDto? {
        if (db.seed.firstShopOrNull() == null) db.seed.shop()
        val invoice = db.seed.issuedSalesInvoice(BigDecimal("10.0000"), number = "RG-${counter++}")
        db.seed.updateSalesInvoice(
            invoice,
            "tse_qr_code_payload" to payloadValue,
            "tse_serial_number" to serial,
            "tse_transaction_number" to 4711L,
            "tse_signature_counter" to 9131L,
            "tse_signature" to signatureValue,
            "tse_start_timestamp" to 1_777_942_923L,
            "tse_timestamp" to 1_777_942_924L,
        )
        // The receipt data reads the record.
        return db.seed.read { SalesInvoiceRecordRepositoryImpl(db.engine, ::currentTimeStamp).findById(invoice)!! }.toTseReceiptData()
    }

    @Test
    fun `sales invoice snapshot is rendered with the payload's ClientID`() {
        assertEquals(
            TseReceiptDataDto(
                transactionNumber = 4711L,
                startTime = "2026-05-05T01:02:03.000Z",
                endTime = "2026-05-05T01:02:04.000Z",
                signatureCounter = 9131L,
                tseSerialNumber = hexSerial,
                clientSerialNumber = "TERM-INV",
                signature = "SIGNATURE",
            ),
            invoiceData(),
        )
    }

    @Test
    fun `sales invoice serial is normalised to hex`() {
        val base64 =
            java.util.Base64
                .getEncoder()
                .encodeToString(ByteArray(32) { (it + 1).toByte() })
        assertEquals(hexSerial, invoiceData(serial = base64)?.tseSerialNumber)
    }

    @Test
    fun `sales invoice without payload, signature or serial yields nothing`() {
        assertNull(invoiceData(payloadValue = null))
        assertNull(invoiceData(signatureValue = ""))
        assertNull(invoiceData(serial = null))
    }
}
