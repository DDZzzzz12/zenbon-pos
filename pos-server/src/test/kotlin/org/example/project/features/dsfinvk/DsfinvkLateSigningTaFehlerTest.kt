package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShopOrNull
import org.example.project.testutils.seed.orderItemInSession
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
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * AEAO zu § 146a Nr. 1.14.1 asks for the outage's times and cause to be documented; DSFinV-K 2.4
 * gives TSE_TA_FEHLER ("Erläuterungen von Problemen in der Kommunikation zwischen
 * Aufzeichnungssystem und TSE") for exactly that. A Vorgang signed late must therefore say so even
 * though it now carries a valid signature, and a still-pending one must name the cause and start.
 */
@Tag("testdb")
@DisplayName("DSFinV-K transactions_tse.csv — TSE_TA_FEHLER documents the Nachsignierung")
class DsfinvkLateSigningTaFehlerTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }
    private val queuedAt = LocalDateTime(2026, 9, 19, 18, 23, 49)

    /** The TSE that was replaced; its serial must still reach tse.csv. */
    private val OLD_DEVICE_SERIAL = "TSE-OLD-DEVICE"

    /** A cancellation signs per batch, so this — not a row id — is its TSE reference. */
    private val CANCELLATION_BATCH = "CANCEL-BATCH-A"

    private val signedAt = LocalDateTime(2026, 9, 19, 18, 40, 2)

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `late-signed, still pending and on-time bills each carry the right TSE_TA_FEHLER`() {
        lateinit var lateBonId: String
        lateinit var pendingBonId: String
        lateinit var onTimeBonId: String

        val fixture = fixture()
        val lateSigning = db.seed.repository<TseLateSigningRepository>()

        val lateTse = signedTse(fixture.now, 11L)
        val late = fixture.bill("LATE-A", lateTse, TseSigningStatus.SIGNED)
        lateSigning.recordQueued(
            TseEntityType.BILL,
            late.toString(),
            queuedAt,
            TseLateSigningReason.TSE_UNAVAILABLE,
            "TSE_UNREACHABLE: mount point missing",
        )
        lateSigning.markSigned(TseEntityType.BILL, late.toString(), signedAt, lateTse)

        val pending = fixture.bill("PEND-A", null, TseSigningStatus.QUEUED)
        lateSigning.recordQueued(
            TseEntityType.BILL,
            pending.toString(),
            queuedAt,
            TseLateSigningReason.TSE_UNAVAILABLE,
            "TSE_UNREACHABLE: mount point missing",
        )

        val onTime = fixture.bill("OK-A", signedTse(fixture.now, 12L), TseSigningStatus.SIGNED)

        lateBonId = "B-$late"
        pendingBonId = "B-$pending"
        onTimeBonId = "B-$onTime"

        val csv = exportTransactionsTse()

        assertEquals(
            "Nachsigniert am 19.09.2026 18:40:02 – TSE nicht erreichbar seit 19.09.2026 18:23:49 " +
                "(TSE_UNREACHABLE: mount point missing)",
            taFehler(csv, lateBonId),
        )
        assertEquals(
            "TSE-Signierung ausstehend (Nachsignierung) – TSE nicht erreichbar seit 19.09.2026 18:23:49 " +
                "(TSE_UNREACHABLE: mount point missing)",
            taFehler(csv, pendingBonId),
        )
        assertEquals("", taFehler(csv, onTimeBonId), "a Vorgang signed on time documents no problem")
    }

    @Test
    fun `a pending bill without a record keeps the plain text`() {
        lateinit var bonId: String
        val fixture = fixture()
        bonId = "B-${fixture.bill("PEND-B", null, TseSigningStatus.QUEUED)}"

        assertEquals("TSE-Signierung ausstehend (Nachsignierung)", taFehler(exportTransactionsTse(), bonId))
    }

    @Test
    fun `an overlong failure text is cut to the field's 200 characters`() {
        lateinit var bonId: String
        val fixture = fixture()
        val bill = fixture.bill("PEND-C", null, TseSigningStatus.QUEUED)
        db.seed.repository<TseLateSigningRepository>().recordQueued(
            TseEntityType.BILL,
            bill.toString(),
            queuedAt,
            TseLateSigningReason.TSE_ERROR,
            "x".repeat(500),
        )
        bonId = "B-$bill"

        val text = taFehler(exportTransactionsTse(), bonId)
        assertEquals(200, text.length)
        assertTrue(text.startsWith("TSE-Signierung ausstehend (Nachsignierung) – TSE-Fehler seit"))
    }

    @Test
    fun `a superseded TANR is an extra unsigned row on the same paid Bon, never a Belegabbruch`() {
        lateinit var bonId: String
        val fixture = fixture()
        val replacement = signedTse(fixture.now, 12L)
        val bill = fixture.bill("SUPER-A", replacement, TseSigningStatus.SIGNED)
        db.fiscal.updateTseTransaction(replacement, "reference_id" to bill.toString(), "entity_type" to TseEntityType.BILL.name)
        // The superseded TANR was signed on the PREVIOUS device: a TSE swap is the likeliest
        // reason a recorded transaction number stopped being open.
        db.fiscal.tseTransaction(
            tseSerialNumber = OLD_DEVICE_SERIAL,
            transactionNumber = 11L,
            processType = "Kassenbeleg-V1",
            startTime = fixture.now,
            tseStartTimestamp = 1_790_000_000L,
            tseMode = TseMode.NORMAL,
            referenceId = bill.toString(),
            entityType = TseEntityType.BILL.name,
            state = TseTransactionState.SUPERSEDED,
            supersededById = replacement,
        )
        bonId = "B-$bill"

        val rows =
            exportTransactionsTse()
                .lineSequence()
                .drop(1)
                .map { line -> line.trimEnd().split(";").map { it.trim('"') } }
                .filter { it.getOrNull(3) == bonId }
                .toList()

        assertEquals(listOf("12", "11"), rows.map { it[5] }, "the Bon carries its signed TANR and the superseded one")
        val superseded = rows.single { it[5] == "11" }
        assertEquals("", superseded[10], "no signature for the superseded TANR")
        assertEquals("", superseded[8], "no processType: the till never received the finish")
        assertEquals("TSE-Transaktion 11 ersetzt durch TANR 12", superseded[11])

        // Built only from the bills' LINKED transactions, the replaced device was missing from the
        // export: the superseded row carried an EMPTY TSE_ID pointing at nothing, and tse.csv named
        // one device. TSE_ID is column 4.
        val replacementRow = rows.single { it[5] == "12" }
        assertTrue(superseded[4].isNotBlank(), "a superseded row must name the device that signed it")
        assertTrue(replacementRow[4].isNotBlank())
        assertTrue(superseded[4] != replacementRow[4], "the two TANRs were signed by different devices")

        val stammTse = assertNotNull(readZipEntry(exportZip(), "tse.csv"))
        val serials =
            stammTse
                .lineSequence()
                .drop(1)
                .filter { it.isNotBlank() }
                .map { line -> line.split(";").map { it.trim('"') } }
                .associate { it[3] to it[4] }
        assertEquals(2, serials.size, "both devices must appear in tse.csv, or the TSE_IDs dangle")
        assertEquals(OLD_DEVICE_SERIAL, serials[superseded[4]])
        assertEquals("TSE-TEST-SERIAL", serials[replacementRow[4]])
    }

    @Test
    fun `a cancellation's superseded TANR names its device too, with no replacement link to follow`() {
        val fixture = fixture()
        val replacement = signedTse(fixture.now, 22L)
        fixture.cancellation(CANCELLATION_BATCH, replacement)
        db.fiscal.updateTseTransaction(replacement, "reference_id" to CANCELLATION_BATCH, "entity_type" to TseEntityType.CANCELLATION.name)
        // A cancellation's TSE reference is its BATCH id, and this superseded row carries NO
        // supersededById — the link is exactly what is missing when the write that would have
        // set it is the one that failed. Collecting by link alone therefore misses it, and its
        // TSE_ID came out empty while the device was absent from tse.csv.
        db.fiscal.tseTransaction(
            tseSerialNumber = OLD_DEVICE_SERIAL,
            transactionNumber = 21L,
            processType = "AVStorno",
            startTime = fixture.now,
            tseStartTimestamp = 1_790_000_000L,
            tseMode = TseMode.NORMAL,
            referenceId = CANCELLATION_BATCH,
            entityType = TseEntityType.CANCELLATION.name,
            state = TseTransactionState.SUPERSEDED,
        )

        val rows =
            exportTransactionsTse()
                .lineSequence()
                .drop(1)
                .filter { it.isNotBlank() }
                .map { line -> line.trimEnd().split(";").map { it.trim('"') } }
                .toList()

        val superseded = rows.single { it[5] == "21" }
        assertTrue(superseded[4].isNotBlank(), "the replaced device must be named on the cancellation's superseded row")
        assertEquals("", superseded[10], "no signature for the superseded TANR")

        val serials =
            assertNotNull(readZipEntry(exportZip(), "tse.csv"))
                .lineSequence()
                .drop(1)
                .filter { it.isNotBlank() }
                .map { line -> line.split(";").map { it.trim('"') } }
                .associate { it[3] to it[4] }
        assertEquals(OLD_DEVICE_SERIAL, serials[superseded[4]], "and its TSE_ID must resolve in tse.csv, not dangle")
    }

    private fun exportZip(): ByteArray =
        runBlocking {
            service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
        }

    private fun exportTransactionsTse(): String = assertNotNull(readZipEntry(exportZip(), "transactions_tse.csv"), "no transactions_tse.csv")

    /** TSE_TA_FEHLER is column 11 of transactions_tse.csv; BON_ID is column 3. */
    private fun taFehler(
        csv: String,
        bonId: String,
    ): String {
        val row =
            csv.lineSequence().drop(1).firstOrNull { line ->
                line
                    .trimEnd()
                    .split(";")
                    .getOrNull(3)
                    ?.trim('"') == bonId
            }
        assertNotNull(row, "$bonId must have a row in transactions_tse.csv")
        return row
            .trimEnd()
            .split(";")
            .map { it.trim('"') }
            .getOrNull(11)
            .orEmpty()
    }

    @Test
    fun `an unsigned Bon names the TANR its TSE opened and never finished, with no signature`() {
        lateinit var abandonedBonId: String
        lateinit var plainBonId: String
        val fixture = fixture()
        // The TSE that signed the period's other Vorgänge, so the device has a TSE_ID.
        fixture.bill("OK-B", signedTse(fixture.now, 21L), TseSigningStatus.SIGNED)
        val abandoned = fixture.bill("ABAN-A", null, TseSigningStatus.CANCELLED)
        db.seed.repository<TseLateSigningRepository>().recordQueued(
            TseEntityType.BILL,
            abandoned.toString(),
            queuedAt,
            TseLateSigningReason.TSE_UNAVAILABLE,
            "TSE_CONNECTION_FAILED",
        )
        // The start reached the device, the finish never did (follow-up 6(b)): a STARTED row the bill does not link.
        db.fiscal.tseTransaction(
            tseSerialNumber = "TSE-TEST-SERIAL",
            transactionNumber = 22L,
            processType = "Kassenbeleg-V1",
            startTime = fixture.now,
            tseStartTimestamp = 1_790_000_000L,
            tseMode = TseMode.NORMAL,
            referenceId = abandoned.toString(),
            entityType = TseEntityType.BILL.name,
            state = TseTransactionState.STARTED,
        )
        abandonedBonId = "B-$abandoned"
        plainBonId = "B-${fixture.bill("FAIL-A", null, TseSigningStatus.FAILED)}"

        val rows =
            exportTransactionsTse()
                .lineSequence()
                .drop(1)
                .map { line -> line.trimEnd().split(";").map { it.trim('"') } }
                .toList()
        val abandonedRow = rows.single { it.getOrNull(3) == abandonedBonId }
        assertTrue(abandonedRow[4].isNotBlank(), "TSE_ID names the device that opened the TANR")
        assertEquals("22", abandonedRow[5], "TSE_TANR")
        assertTrue(abandonedRow[6].isNotBlank(), "TSE_TA_START")
        assertEquals("", abandonedRow[7], "no TSE_TA_ENDE: never finished")
        assertEquals("", abandonedRow[10], "no signature")
        assertEquals(
            "TSE-Signierung abgebrochen, TSE-Transaktion 22 gestartet, nicht abgeschlossen – TSE nicht erreichbar seit " +
                "19.09.2026 18:23:49 (TSE_CONNECTION_FAILED)",
            abandonedRow[11],
        )
        assertEquals(1, rows.count { it.getOrNull(3) == abandonedBonId }, "one row: the open TANR is not an extra row")

        // A FAILED Bon whose start never reached the device has no TANR to name.
        val plain = rows.single { it.getOrNull(3) == plainBonId }
        assertEquals("", plain[5])
        assertEquals("TSE-Ausfall: Signierung fehlgeschlagen", plain[11])
    }

    private fun signedTse(
        now: LocalDateTime,
        number: Long,
    ): Long =
        db.fiscal.tseTransaction(
            tseSerialNumber = "TSE-TEST-SERIAL",
            transactionNumber = number,
            processType = "Kassenbeleg-V1",
            processDataHash = "hash",
            signature = "signature-bytes",
            signatureCounter = number,
            signatureAlgorithm = "ecdsa-plain-SHA384",
            startTime = now,
            endTime = now,
            tseMode = TseMode.NORMAL,
        )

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

    private inner class Fixture(
        val now: LocalDateTime,
        private val admin: EmployeeRecord,
        private val cash: PaymentTypeRecord,
        private val session: Long,
        private val zBon: Long,
    ) {
        fun bill(
            number: String,
            tse: Long?,
            status: TseSigningStatus,
        ): Long {
            val bill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = session,
                    billNumber = number,
                    billAmount = BigDecimal("10.00"),
                    paidAmount = BigDecimal("10.00"),
                    tips = BigDecimal.ZERO,
                    startTime = now,
                    endTime = now,
                    zBonId = this@Fixture.zBon,
                    tseTransactionId = tse,
                    tseSigningStatus = status,
                )
            db.fiscal.payment(
                billId = bill,
                paymentTypeId = cash.id,
                amount = BigDecimal("10.00"),
                currency = "EUR",
                paymentStatus = PaymentStatus.COMPLETED,
                paymentTime = now,
            )
            return bill
        }

        /** One cancel action, signed as a batch — the batch id is its TSE reference, not the row id. */
        fun cancellation(
            batch: String,
            tse: Long?,
        ): Long {
            val item = db.seed.orderItemInSession(session, ItemStatus.CANCELLED)
            return db.fiscal.cancellation(
                orderItemId = item,
                batchId = batch,
                reason = "test storno",
                employeeId = admin.id,
                createdAt = now,
                zBonId = this@Fixture.zBon,
                tseTransactionId = tse,
                tseSigningStatus = TseSigningStatus.SIGNED,
                isTraining = false,
            )
        }
    }

    private fun fixture(): Fixture {
        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val tws = db.seed.tableSession("TSELATE1")
        val now = currentTimeStamp()
        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-TSE-LATE-TEST",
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
        return Fixture(now, admin, cash, tws.sessionId, zBon)
    }
}
