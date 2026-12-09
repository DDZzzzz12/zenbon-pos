package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShopOrNull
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A closing's Kassendifferenz signed by the DESIGNATED till (spec 2026-10-09-zbon-close-anywhere)
 * is attributed to that till by the exporter as it stands: TERMINAL_ID follows the signing ClientID
 * (DSFinV-K Anhang E p. 85), not the till that triggered the closing, and the unsigned `CASH_SALE`
 * aggregate contributes no Vorgang at all.
 */
@Tag("testdb")
@DisplayName("DSFinV-K: movements signed by the designated till name that till")
class DsfinvkDesignatedSignerAttributionTest {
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

    private var nextTanr = 100L

    private fun till(code: String): Long {
        val now = currentTimeStamp()
        return db.fiscal.terminal(
            deviceId = "device-$code",
            clientId = code,
            terminalSerialNr = "HW-$code",
            role = TerminalRole.CASHIER.name,
            tseClientRegistered = true,
            registeredAt = now,
            lastSeenAt = now,
        )
    }

    private fun tse(clientId: String): Long {
        val tanr = nextTanr++
        val now = currentTimeStamp()
        return db.fiscal.tseTransaction(
            tseSerialNumber = "A1B2C3D4".repeat(8),
            transactionNumber = tanr,
            signatureCounter = tanr,
            signature = "sig-$tanr",
            signatureAlgorithm = "ecdsa-plain-SHA384",
            publicKey = "pubkey",
            processType = "Kassenbeleg-V1",
            processDataHash = "pd-$tanr",
            clientId = clientId,
            startTime = now,
            endTime = now,
            tseTimestamp = 1_759_000_000L + tanr,
            tseMode = org.example.project.core.domain.enums.setup.TseMode.NORMAL,
        )
    }

    @Test
    fun `the Kassendifferenz names the designated till and the aggregate is absent`() {
        var differenceBon = ""
        var aggregateBon = ""
        var billBon = ""
        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
        val session = db.seed.tableSession("DSIG").sessionId
        val till1 = till("TER-001")
        val designated = till("TER-002")
        val book = db.seed.fiscalBook(shop.shopId)
        db.seed.write { db.seed.repository<CashBookRecordRepository>().setSigningTerminal(book.id, designated) }
        val now = currentTimeStamp()

        billBon =
            "B-" +
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "DSIG-1",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
                terminalId = till1,
                tseTransactionId = tse("TER-001"),
                tseSigningStatus = TseSigningStatus.SIGNED,
            )

        fun entry(
            type: KassenbuchEntryType,
            number: String,
            aggregate: Boolean,
            signedBy: Long?,
        ): String =
            "KB-" +
                db.fiscal.kassenbuchHeader(
                    shopId = shop.shopId,
                    cashBookId = book.id,
                    employeeId = admin.id,
                    entryType = type,
                    belegNr = number,
                    belegDatum = "09.10.2026",
                    belegtext = number,
                    waehrung = "EUR",
                    totalAmount = BigDecimal("1.00"),
                    currentBalance = BigDecimal("1.00"),
                    zBonId = zBon,
                    createdAt = now,
                    isZbonAggregate = aggregate,
                    tseTransactionId = signedBy,
                    tseSigningStatus = if (signedBy == null) TseSigningStatus.NOT_APPLICABLE else TseSigningStatus.SIGNED,
                )

        // Closing triggered at TER-001 (or the adminApp); the difference is signed by the designated TER-002.
        differenceBon = entry(KassenbuchEntryType.CASH_SHORTAGE, "DSIG-DIFF", aggregate = false, signedBy = tse("TER-002"))
        aggregateBon = entry(KassenbuchEntryType.CASH_SALE, "DSIG-AGG", aggregate = true, signedBy = null)

        val csv = export()
        val terminalIdByBon = csv.getValue("transactions.csv").associate { it["BON_ID"] to it["TERMINAL_ID"].orEmpty() }
        assertEquals("TER-002", terminalIdByBon.getValue(differenceBon))
        assertEquals("TER-001", terminalIdByBon.getValue(billBon))
        assertFalse(aggregateBon in terminalIdByBon.keys, "the unsigned aggregate is no Vorgang")
        assertTrue(
            csv.getValue("slaves.csv").any { it["TERMINAL_SERIENNR"] == "TER-002" },
            "slaves.csv lists the designated till under its proven ClientID",
        )
    }

    private fun export(): Map<String, List<Map<String, String>>> {
        val zip =
            runBlocking {
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            }
        val files = mutableMapOf<String, List<Map<String, String>>>()
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name.substringAfterLast('/')
                if (name.endsWith(".csv")) {
                    val lines =
                        zis
                            .readBytes()
                            .decodeToString()
                            .split("\r\n")
                            .filter { it.isNotBlank() }
                    val header = lines.first().split(";").map { it.trim('"') }
                    files[name] = lines.drop(1).map { line -> header.zip(line.split(";").map { it.trim('"') }).toMap() }
                }
                entry = zis.nextEntry
            }
        }
        return files
    }
}
