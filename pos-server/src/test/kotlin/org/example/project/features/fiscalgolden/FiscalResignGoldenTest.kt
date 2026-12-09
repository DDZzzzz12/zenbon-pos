package org.example.project.features.fiscalgolden

import org.example.project.testutils.seed.TestSql
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `resign` golden of the fiscal characterisation, taken over one run of [ResignGoldenScenario]:
 * what the device was asked and answered (`resign/device-calls.txt`), the TSE and queue rows and
 * the signing stamps on the bills, the order, the cancellation and the Kassenbuch header
 * (`resign/rows/<table>.txt`), and the TSE audit rows (`resign/audit.txt`). Rewritten by N1 (UUIDs)
 * and N2 (document root) only; `tse_signing_queue.next_retry_at` is left out (N5), and
 * so is `transaction_audit_log.transaction_id` (`TXN-<random uuid>`).
 */
@Tag("testdb")
class FiscalResignGoldenTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    @Test
    fun `the resign scenario reaches every path`() =
        ResignGoldenScenario().app { _, result ->
            sql = result.sql
            val refs = result.references
            val tx = rows("tse_transaction", TSE_TRANSACTION)
            val superseded = tx.filter { it["state"] == "SUPERSEDED" }
            assertEquals(
                listOf("B", "KB", "ORDER", "E", "J").map(refs::getValue),
                superseded.map { it["reference_id"] },
                "superseded rows (R5, R7, R8, R10, R15): $superseded",
            )
            assertEquals(
                listOf(true, true, true, false, true),
                superseded.map { it["superseded_by_id"] != NULL },
                "R10's SIMULATION supersede links no replacement: $superseded",
            )
            val explanations = rows("tse_explanation", TSE_EXPLANATION)
            assertEquals(5, explanations.count { it["category"] == "SUPERSEDED" }, "SUPERSEDED explanations: $explanations")

            val finished = result.device.finishedTanrs()
            assertEquals(finished.distinct(), finished, "a TANR finished twice: ${result.device.log()}")

            val started = tx.filter { it["state"] == "STARTED" }.map { it["reference_id"] }
            assertEquals(listOf("H", "I", "K").map(refs::getValue), started, "STARTED rows at the end")

            val queue = rows("tse_signing_queue", TSE_SIGNING_QUEUE).associate { (it["entity_type"] + ":" + it["reference_id"]) to it["signing_status"] }
            val expectedQueue =
                listOf("A", "B", "E", "F", "G", "J").associate { "BILL:${refs.getValue(it)}" to "SIGNED" } +
                    mapOf(
                        "KASSENBUCH:${refs.getValue("KB")}" to "SIGNED",
                        "CANCELLATION:${refs.getValue("CANCEL")}" to "SIGNED",
                        "BILL:${refs.getValue("H")}" to "CANCELLED",
                        "BILL:${refs.getValue("I")}" to "FAILED",
                        // R16: the lease is live, so the batch must not claim it.
                        "BILL:${refs.getValue("K")}" to "PROCESSING",
                    )
            assertEquals(expectedQueue, queue, "queue statuses (the R8 order is re-signed live, never queued)")
            assertEquals(1, result.swept, "R11's sweep re-queued F")

            // R15: the lost reply on a queue attempt counts a retry and records the possible double signature.
            val j = result.jAfterLostReply
            assertTrue(j.getValue("retry_count").toInt() >= 1, "J after the lost reply: $j")
            assertEquals("TSE_COMMUNICATION_TIMEOUT", j["last_error_code"], "J after the lost reply: $j")
            val doubleSign = audit().lines().filter { "|TSE_POSSIBLE_DOUBLE_SIGN|" in it }
            // One from the live sale of BILL 2, whose answer was lost at 10:00 (follow-up 6(c)), one from BILL 8's late signing.
            assertEquals(2, doubleSign.size, "TSE_POSSIBLE_DOUBLE_SIGN rows: $doubleSign")
            assertTrue("|BILL|${refs.getValue("J")}|" in doubleSign.single { "|Nachsignieren " in it }, "the late-signing double-sign row names J: $doubleSign")
            assertEquals(1, doubleSign.count { "|Live-Signierung BILL " in it }, "one live-sale double-sign row: $doubleSign")

            val late = rows("tse_late_signing", TSE_LATE_SIGNING).associateBy { it["reference_id"] }
            assertTrue(late.getValue(refs.getValue("H"))["abandoned_at"] != NULL, "H is abandoned: $late")

            // Follow-up 6(b): I's FAILED Nachsignierung closes its record and is audited; H and I each explain the
            // TANR they leave open (1022, 1023) with a SYSTEM ORPHAN_ABORT entry.
            val failedAt = rows("tse_late_signing", listOf("reference_id", "failed_at")).associate { it["reference_id"] to it["failed_at"] }
            assertTrue(failedAt.getValue(refs.getValue("I")) != NULL, "I is failed: $failedAt")
            assertEquals(listOf(refs.getValue("I")), failedAt.filterValues { it != NULL }.keys.toList(), "only I failed: $failedAt")
            val failedAudit =
                TableDump
                    .dump(sql, "transaction_audit_log", listOf("operation", "entity_type", "entity_id"), "id")
                    .lines()
                    .filter { it.startsWith("TSE_QUEUE_FAILED|") }
            assertEquals(listOf("TSE_QUEUE_FAILED|BILL|${refs.getValue("I")}"), failedAudit, "the FAILED audit row")
            val orphan = rows("tse_explanation", listOf("tanr_from", "category", "source")).filter { it["category"] == "ORPHAN_ABORT" }
            assertEquals(listOf("1022", "1023"), orphan.map { it["tanr_from"] }, "ORPHAN_ABORT entries: $orphan")
            assertTrue(orphan.all { it["source"] == "SYSTEM" }, "ORPHAN_ABORT entries: $orphan")
            assertEquals("TSE_UNAVAILABLE", late.getValue(refs.getValue("F"))["reason_code"], "F keeps its original cause: $late")

            val header = rows("kassenbuch_header", KASSENBUCH_HEADER).single { it["id"] == refs.getValue("KB") }
            assertEquals("SIGNED", header["tse_signing_status"], "the Kassenbuch header after R7: $header")
            assertTrue(header["tse_transaction_id"] != NULL, "the Kassenbuch header is linked: $header")
        }

    @Test
    fun `resign rows, device calls and audit match the goldens`() =
        ResignGoldenScenario().app { _, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath)
            val texts = linkedMapOf<String, String>()
            texts["resign/device-calls.txt"] = result.device.log()
            DUMPS.forEach { (table, columns) -> texts["resign/rows/$table.txt"] = TableDump.dump(sql, table, columns, "id") }
            texts["resign/audit.txt"] = audit()
            val normalized = texts.mapValues { (_, text) -> normalizer.normalize(text) }
            GoldenFiles.assertAll(normalized.map { (name, text) -> { GoldenFiles.assertText(name, text) } })
        }

    /** The four TSE audit operations, by id; `transaction_id` left out (random). */
    private fun audit(): String {
        val dump = TableDump.dump(sql, "transaction_audit_log", listOf("operation") + AUDIT, "id")
        val lines = dump.lines().filter { it.isNotEmpty() }
        val kept = lines.drop(1).filter { line -> line.substringBefore("|") in AUDITED_OPERATIONS }
        return (listOf(AUDIT.joinToString("|")) + kept.map { it.substringAfter("|") }).joinToString("\n", postfix = "\n")
    }

    /** Rows of [table] as column → value, read through [TableDump]; NULL is [NULL]. */
    private fun rows(
        table: String,
        columns: List<String>,
    ): List<Map<String, String>> =
        TableDump
            .dump(sql, table, columns, "id")
            .lines()
            .drop(1)
            .filter { it.isNotEmpty() }
            .map { line -> columns.zip(line.split("|")).toMap() }

    private companion object {
        const val NULL = "∅"

        val TSE_TRANSACTION =
            listOf(
                "id",
                "tse_serial_number",
                "transaction_number",
                "process_type",
                "process_data_hash",
                "signature",
                "start_time",
                "end_time",
                "client_id",
                "tse_mode",
                "reference_id",
                "entity_type",
                "exported_file_reference",
                "tse_timestamp",
                "tse_start_timestamp",
                "signature_counter",
                "signature_algorithm",
                "log_time_format",
                "public_key",
                "certificate",
                "state",
                "superseded_by_id",
                "tse_serial_hex",
            )

        /** Every column but `next_retry_at` (N5: kept out of the golden; written from the shop clock since follow-up 5). */
        val TSE_SIGNING_QUEUE =
            listOf(
                "id",
                "reference_id",
                "open_tse_transaction_number",
                "entity_type",
                "process_type",
                "process_data",
                "client_id",
                "signing_status",
                "retry_count",
                "max_retries",
                "last_error",
                "last_error_code",
                "created_at",
                "last_attempt_at",
                "signed_at",
                "priority",
                "tse_transaction_id",
            )

        val TSE_LATE_SIGNING =
            listOf("id", "entity_type", "reference_id", "queued_at", "reason_code", "reason_text", "signed_at", "tse_transaction_id", "abandoned_at")

        val TSE_EXPLANATION =
            listOf("id", "tse_serial_hex", "tanr_from", "tanr_to", "category", "text", "source", "created_at", "created_by_employee_id", "supersedes_id")

        val KASSENBUCH_HEADER = listOf("id", "beleg_nr", "tse_transaction_id", "tse_signing_status")

        val DUMPS =
            listOf(
                "tse_transaction" to TSE_TRANSACTION,
                "tse_signing_queue" to TSE_SIGNING_QUEUE,
                "tse_late_signing" to TSE_LATE_SIGNING,
                "tse_explanation" to TSE_EXPLANATION,
                "bill" to listOf("id", "bill_number", "tse_transaction_id", "tse_signing_status"),
                "t_order" to listOf("id", "tse_transaction_id", "tse_signing_status"),
                "cancellation" to listOf("id", "batch_id", "tse_transaction_id", "tse_signing_status"),
                "kassenbuch_header" to KASSENBUCH_HEADER,
            )

        val AUDIT =
            listOf(
                "employee_id",
                "authorization_type",
                "operation",
                "entity_type",
                "entity_id",
                "entity_name",
                "device_id",
                "reason",
                "fiscal_record_id",
                "metadata",
                "timestamp",
            )

        val AUDITED_OPERATIONS = setOf("TSE_QUEUE_SIGNED", "TSE_POSSIBLE_DOUBLE_SIGN", "TSE_TRANSACTION_SUPERSEDED", "TSE_QUEUE_CANCELLED")
    }
}
