package org.example.project.features.fiscalgolden

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.tse.domain.service.TseTransactionService
import org.example.project.testutils.seed.TestSql
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Golden (c) of the fiscal characterisation: what every fiscal signing of [FiscalGoldenScenario]
 * hands the TSE, in call order — Kassenbuch entries, the correction, the drawer count, the
 * Geldtransit, the queue retry, the sweeper's re-queued sale, the Z-Bon closing and its Vorgänge, the
 * tip payout, the table-service order with its cancelled line, and the sales of both tills.
 *
 * Taken twice: with a NORMAL device (start → finish, the production path) into
 * `signing/device-calls-normal.txt`, and with a SIMULATION device (one-shot `quickSign`) into
 * `signing/device-calls.txt`.
 */
@Tag("testdb")
class FiscalSigningGoldenTest {
    @TempDir
    lateinit var docRoot: File

    private lateinit var sql: TestSql

    @Test
    fun `the scenario covers every business case`() =
        FiscalGoldenScenario(docRoot, TseMode.NORMAL.name).app { _, result ->
            sql = result.sql
            assertLandmarks(result)
            val calls = result.device.calls()
            assertTrue(calls.any { it.method == "startTransaction" }, "no startTransaction in NORMAL mode")
            assertTrue(calls.any { it.method == "finishTransaction" }, "no finishTransaction in NORMAL mode")
            assertTrue(calls.none { it.method == "quickSign" }, "NORMAL mode signs start -> finish only")
            assertStartsFinishedInOrder(calls)
        }

    @Test
    fun `the SIMULATION scenario covers every business case`() =
        FiscalGoldenScenario(docRoot, TseMode.SIMULATION.name).app { _, result ->
            sql = result.sql
            assertLandmarks(result)
            assertTrue(result.device.calls().all { it.method == "quickSign" }, "SIMULATION mode signs with quickSign only")
        }

    @Test
    fun `NORMAL signing calls match the golden`() =
        FiscalGoldenScenario(docRoot, TseMode.NORMAL.name).app { _, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath)
            GoldenFiles.assertText("signing/device-calls-normal.txt", normalizer.normalize(result.device.log()))
        }

    @Test
    fun `signing calls match the golden`() =
        FiscalGoldenScenario(docRoot, TseMode.SIMULATION.name).app { _, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath)
            GoldenFiles.assertText("signing/device-calls.txt", normalizer.normalize(result.device.log()))
        }

    /**
     * Walks the calls in order: every update or finish addresses the TANR of the latest still-open
     * start of the same client, every finish closes it, and no start is left open at the end. So each
     * started TANR is finished exactly once, by the Vorgang that started it.
     */
    private fun assertStartsFinishedInOrder(calls: List<RecordingTseDevice.DeviceCall>) {
        val open = mutableMapOf<String, ArrayDeque<Long>>()
        calls.forEach { call ->
            when (call.method) {
                "startTransaction" -> open.getOrPut(call.clientId) { ArrayDeque() }.addLast(checkNotNull(call.tanr) { "#${call.seq} issued no TANR" })
                "updateTransaction", "finishTransaction" -> {
                    val pending = open[call.clientId].orEmpty()
                    assertEquals(pending.lastOrNull(), call.tanr, "#${call.seq} ${call.method} addresses the TANR its client started last")
                    if (call.method == "finishTransaction") open.getValue(call.clientId).removeLast()
                }
            }
        }
        assertTrue(open.values.all { it.isEmpty() }, "started TANRs never finished: $open")
    }

    /** What both modes must show: both tills, the process types, the outage recovery, the TANR sequence. */
    private fun assertLandmarks(result: FiscalGoldenScenario.Result) {
        val calls = result.device.calls()

        listOf(result.t1ClientId, result.t2ClientId).forEach { client ->
            assertTrue(calls.any { it.clientId == client }, "no signing call for client $client: ${result.device.log()}")
        }
        assertEquals(EXPECTED_PROCESS_TYPES, calls.map { it.processType }.toSet(), "process types signed by the scenario")

        val afterRecovery = calls.drop(result.callsBeforeRecovery)
        assertEquals(1, afterRecovery.count { it.processData == result.queuedEinlageData }, "the queued Einlage is signed exactly once")
        assertEquals(1, afterRecovery.count { it.processData == result.sweptSaleData }, "the swept sale is signed exactly once")

        val tanrs = result.device.tanrs()
        assertTrue(tanrs.isNotEmpty(), "the device issued no TANR")
        assertEquals(tanrs.distinct(), tanrs, "TANRs are unique")
        assertTrue(tanrs.zipWithNext().all { (a, b) -> b > a }, "TANRs are strictly increasing: $tanrs")

        assertClosingVorgaengeSigned(result)
    }

    /**
     * The Z-Bon's own Vorgänge (follow-up 7): the fiscal Kassenbuch entries the closing itself wrote at
     * [CLOSING_AT] — its Geldtransit of the drawer's cash to the safe — other than the Z-Bon's aggregate entry. Each one
     * is linked to the closing, carries a TSE transaction, and the device signed exactly that TANR with exactly that
     * processData once, as a `Kassenbeleg-V1` of a non-taxable movement (only the fifth VAT slot is non-zero).
     */
    private fun assertClosingVorgaengeSigned(result: FiscalGoldenScenario.Result) {
        val vorgaenge =
            sql
                .rows(
                    "SELECT h.beleg_nr, t.transaction_number, t.process_data_hash FROM kassenbuch_header h " +
                        "JOIN cash_book b ON b.id = h.cash_book_id LEFT JOIN tse_transaction t ON t.id = h.tse_transaction_id " +
                        "WHERE h.zbon_id = ? AND NOT h.is_zbon_aggregate AND b.is_fiscal AND h.created_at >= ?",
                    result.closing.id,
                    CLOSING_AT,
                ).map { row ->
                    Triple(row["beleg_nr"] as String, (row["transaction_number"] as Number?)?.toLong(), row["process_data_hash"] as String?)
                }
        assertTrue(vorgaenge.isNotEmpty(), "the closing wrote no fiscal Kassenbuch Vorgang of its own")
        val signingCalls = result.device.calls().filter { it.method == "finishTransaction" || it.method == "quickSign" }
        vorgaenge.forEach { (belegNr, storedTanr, storedData) ->
            val tanr = assertNotNull(storedTanr, "closing Vorgang $belegNr carries no TSE transaction")
            val processData = assertNotNull(storedData, "closing Vorgang $belegNr carries no signed processData")
            val signed = signingCalls.filter { it.tanr == tanr }
            assertEquals(1, signed.size, "closing Vorgang $belegNr (TANR $tanr) is signed exactly once: $signed")
            assertEquals(processData, signed.single().processData, "closing Vorgang $belegNr: the device signed the stored processData")
            assertEquals(TseTransactionService.PROCESS_TYPE_RECEIPT, signed.single().processType, "closing Vorgang $belegNr")
            assertTrue(Regex("""Beleg\^0\.00_0\.00_0\.00_0\.00_-?\d+\.\d{2}\^-?\d+\.\d{2}:Bar""").matches(processData), processData)
        }
    }

    private companion object {
        /** When the scenario closes the day (step 9 of [FiscalGoldenScenario]). */
        val CLOSING_AT = LocalDateTime(2026, 3, 2, 22, 0)

        /**
         * `Kassenbeleg-V1` for sales, Kassenbuch entries and the closing's Vorgänge (see the KDoc of
         * `KassenbuchSigningPayload`); `Bestellung-V1` for the table-service order and its cancellation.
         */
        val EXPECTED_PROCESS_TYPES = setOf(TseTransactionService.PROCESS_TYPE_RECEIPT, TseTransactionService.PROCESS_TYPE_ORDER)
    }
}
