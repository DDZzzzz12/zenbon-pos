package org.example.project.features.fiscalgolden

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Goldens (d), (e) and (f) of the fiscal characterisation, all taken over one run of
 * [FiscalGoldenScenario] (NORMAL device) at `2026-03-04T08:00`:
 *
 * - (d) the Z-Bon: the closing's reply (`zbon/create-reply.json`) and `ZBonService.getReportById` of it
 *   (`zbon/report.json`);
 * - (e) the rows: every column of the 17 fiscal tables and the fiscal stamps on the ecr and document
 *   rows (`rows/<table>.txt`, [TableDump]);
 * - (f) the month close of March 2026 as the manager sees it (`monthlyclose/2026-03.json`).
 *
 * JSON is pretty-printed from the parsed text, so only content is compared; every text then goes
 * through one [GoldenNormalizer] in a fixed order, so the UUID tokens are numbered the same way on
 * every run.
 */
@Tag("testdb")
class FiscalRowsGoldenTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    @Test
    fun `rows, Z-Bon and monthly close match the goldens`() =
        FiscalGoldenScenario(docRoot).app { client, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath, result.runDate)
            val report = GlobalContext.get().get<ZBonService>().getReportById(result.closing.id)
            val texts = linkedMapOf<String, String>()
            texts["zbon/create-reply.json"] = zbonJson(result.closing)
            texts["zbon/report.json"] = zbonJson(report)
            DUMPS.forEach { texts["rows/${it.table}.txt"] = TableDump.dump(sql, it.table, it.columns, it.orderBy, it.cell(normalizer, docRoot)) }
            texts["monthlyclose/2026-03.json"] = monthlyClose(client, result.seed)

            val normalized = texts.mapValues { (_, text) -> normalizer.normalize(text) }
            GoldenFiles.assertAll(normalized.map { (name, text) -> { GoldenFiles.assertText(name, text) } })
        }

    @Test
    fun `the dumps cover the scenario`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            sql = result.sql
            val headers = rows("kassenbuch_header", "beleg_nr")
            assertTrue(headers.size >= 12, "kassenbuch_header rows: ${headers.size}")
            // Beleg numbers are `<yyyy>-<mm>-<seq, 4 digits>` per book (`KassenbuchEntryWriter.nextBelegNr`).
            listOf("2026-03-0010", "2026-03-0011").forEach { nr ->
                assertTrue(headers.any { it[0] == nr }, "no kassenbuch_header with beleg_nr $nr: ${headers.map { it[0] }}")
            }
            assertEquals(1, rows("cash_book_close", "id").size, "cash_book_close rows")
            assertTrue(rows("employee_tip_payout", "id").isNotEmpty(), "no employee_tip_payout row")
            val late = rows("tse_late_signing", "signed_at")
            assertTrue(late.size >= 2, "tse_late_signing rows: ${late.size}")
            assertTrue(late.all { it[0] != "∅" }, "tse_late_signing row without signed_at: $late")
            assertEquals(listOf(listOf("1")), rows("zbon", "zbon_nummer"), "exactly one zbon, number 1")

            // Every table the goldens hold rows for, so a broken scenario cannot record an empty table.
            listOf(
                "tse_transaction",
                "tax_group",
                "zbon_payment_summary",
                "zbon_stamm_terminals",
                "employee_zbon_summary",
                "employee_zbon_payment_breakdown",
                "kassenbuch_line_item",
                "cash_book",
                "voucher",
                "voucher_redeem",
                "table_session",
                "bill",
            ).forEach { table -> assertTrue(rows(table, DUMPS.single { it.table == table }.orderBy).isNotEmpty(), "no $table row") }
            val queue = rows("tse_signing_queue", "signing_status")
            assertTrue(queue.isNotEmpty() && queue.all { it[0] == "SIGNED" }, "tse_signing_queue after the recovery: $queue")

            // The table-service flow (step 3b): an order and a cancellation, both signed and closed into the Z-Bon.
            listOf("t_order", "cancellation").forEach { table ->
                val stamped = rows(table, "zbon_id", "tse_transaction_id", "tse_signing_status")
                assertTrue(stamped.isNotEmpty(), "no $table row")
                assertTrue(stamped.all { it[0] == "1" && it[1] != "∅" && it[2] == "SIGNED" }, "$table stamps: $stamped")
            }

            val documentTypes = rows("documents", "file_type").map { it[0] }.toSet()
            listOf("EIGENBELEG", "ZBON_REPORT").forEach { type -> assertTrue(type in documentTypes, "no $type document: $documentTypes") }
        }

    /** Rows of [table] as their [columns] values, read through [TableDump] (header dropped). */
    private fun rows(
        table: String,
        vararg columns: String,
    ): List<List<String>> =
        TableDump
            .dump(sql, table, columns.toList(), DUMPS.single { it.table == table }.orderBy)
            .lines()
            .drop(1)
            .filter { it.isNotEmpty() }
            .map { it.split("|") }

    private fun zbonJson(dto: ZBonDto.ZBonResponseDto): String = pretty(dtoJson.encodeToString(ZBonDto.ZBonResponseDto.serializer(), dto))

    private suspend fun monthlyClose(
        client: HttpClient,
        seed: TestSeed,
    ): String {
        seed.manager(employeeNumber = "GOLD_MGR", username = "manager")
        val token = TestAuthHelper.loginAs(client, "manager")
        val response =
            client.get(
                "/api/v1/monthly-close?periodStart=2026-03-01T00:00:00&periodEnd=2026-04-01T00:00:00" +
                    "&comparePreviousPeriod=false&cadence=MANUAL",
            ) { bearerAuth(token) }
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, text)
        return pretty(text)
    }

    /** The `MonthlyCloseCharacterisationTest.normalise` form: parsed, then pretty-printed. */
    private fun pretty(json: String): String = prettyJson.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(json))

    /**
     * One dumped table: the columns in the golden, explicit, and the primary key it is ordered by.
     * [documentNames] marks the `documents` dump, the only one whose `filename`/`file_path` get N6.
     */
    internal class Dump(
        val table: String,
        val columns: List<String>,
        val orderBy: String = "id",
        val documentNames: Boolean = false,
    ) {
        fun cell(
            normalizer: GoldenNormalizer,
            docRoot: File,
        ): (String, String, Map<String, String?>) -> String =
            { column, value, row ->
                if (documentNames && column in DOCUMENT_NAME_COLUMNS) {
                    val file = row["file_path"]?.let { File(docRoot, it) }
                    normalizer.normalizeDocumentName(value, file?.takeIf { it.isFile }?.readBytes())
                } else {
                    value
                }
            }
    }

    internal companion object {
        private val prettyJson = Json { prettyPrint = true }

        /** The `documents` columns N6 applies to. */
        private val DOCUMENT_NAME_COLUMNS = setOf("filename", "file_path")

        /** Every field of the DTO, defaults included, so a field equal to its default is still pinned. */
        private val dtoJson = Json { encodeDefaults = true }

        /** Every dumped table; also read by the `kassenbuch-writes` goldens, which dump some of them with the same columns. */
        internal val DUMPS =
            listOf(
                // ── the 17 fiscal tables, every column ──
                Dump(
                    "tse_transaction",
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
                    ),
                ),
                Dump(
                    "tse_signing_queue",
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
                        "next_retry_at",
                        "priority",
                        "tse_transaction_id",
                    ),
                ),
                Dump(
                    "tse_late_signing",
                    listOf("id", "entity_type", "reference_id", "queued_at", "reason_code", "reason_text", "signed_at", "tse_transaction_id", "abandoned_at"),
                ),
                Dump(
                    "tse_explanation",
                    listOf(
                        "id",
                        "tse_serial_hex",
                        "tanr_from",
                        "tanr_to",
                        "category",
                        "text",
                        "source",
                        "created_at",
                        "created_by_employee_id",
                        "supersedes_id",
                    ),
                ),
                Dump(
                    "tse_export_archive",
                    listOf(
                        "id",
                        "file_name",
                        "file_path",
                        "tse_serial_hex",
                        "tanr_from",
                        "tanr_to",
                        "signature_counter_from",
                        "signature_counter_to",
                        "log_time_from",
                        "log_time_to",
                        "size_bytes",
                        "sha256",
                        "origin",
                        "created_at",
                        "created_by_employee_id",
                    ),
                ),
                Dump(
                    "zbon",
                    listOf(
                        "zbon_id",
                        "shop_info_id",
                        "employee_id",
                        "start_time",
                        "end_time",
                        "cancelled_amount",
                        "total_discounts",
                        "total_promotions",
                        "total_pos_revenue",
                        "total_receivable_cleared",
                        "admin_tip_revenue",
                        "opening_balance",
                        "expenses",
                        "cash_revenue",
                        "closing_balance",
                        "created_at",
                        "training_revenue",
                        "training_bill_count",
                        "refund_amount",
                        "storno_bill_count",
                        "rebook_storno_count",
                        "rebook_storno_amount",
                        "zbon_nummer",
                        "stamm_name",
                        "stamm_strasse",
                        "stamm_plz",
                        "stamm_ort",
                        "stamm_land",
                        "stamm_stnr",
                        "stamm_ustid",
                        "stamm_kasse_snapshot_at",
                        "stamm_kasse_brand",
                        "stamm_kasse_modell",
                        "stamm_kasse_sw_brand",
                        "stamm_kasse_sw_version",
                    ),
                    orderBy = "zbon_id",
                ),
                Dump(
                    "zbon_stamm_terminals",
                    listOf(
                        "id",
                        "zbon_id",
                        "terminal_id",
                        "terminal_brand",
                        "terminal_modell",
                        "terminal_seriennr",
                        "terminal_sw_brand",
                        "terminal_sw_version",
                    ),
                ),
                Dump("zbon_payment_summary", listOf("id", "zbon_id", "payment_type_name", "currency", "amount")),
                Dump(
                    "zbon_promotion_summary",
                    listOf("id", "zbon_id", "promotion_id", "promotion_name", "discount_type", "times_applied", "total_deducted", "created_at"),
                ),
                Dump("tax_group", listOf("id", "vat_id", "net_amount", "tax_amount", "gross_amount", "zbon_id")),
                Dump("employee_zbon_summary", listOf("id", "z_bon_id", "employee_id", "tips", "total_revenue", "created_at")),
                Dump("employee_zbon_payment_breakdown", listOf("id", "employee_zbon_summary_id", "payment_type_id", "currency", "amount")),
                Dump(
                    "employee_tip_payout",
                    listOf(
                        "id",
                        "zbon_id",
                        "employee_id",
                        "kassenbuch_header_id",
                        "method",
                        "amount",
                        "created_by_employee_id",
                        "created_at",
                        "reverses_payout_id",
                    ),
                ),
                Dump(
                    "kassenbuch_header",
                    listOf(
                        "id",
                        "shop_id",
                        "cash_book_id",
                        "counterparty_book_id",
                        "transfer_id",
                        "employee_id",
                        "entry_type",
                        "beleg_nr",
                        "beleg_datum",
                        "belegtext",
                        "waehrung",
                        "bu",
                        "gegenkonto",
                        "kost1",
                        "kost2",
                        "nachricht",
                        "late_booking_reason",
                        "total_amount",
                        "current_balance",
                        "tse_transaction_id",
                        "zbon_id",
                        "tse_signing_status",
                        "linked_document_id",
                        "corrects_header_id",
                        "correction_role",
                        "is_locked",
                        "is_zbon_aggregate",
                        "created_at",
                    ),
                ),
                Dump(
                    "kassenbuch_line_item",
                    listOf(
                        "id",
                        "header_id",
                        "line_number",
                        "vorz_betrag",
                        "ust_satz",
                        "belegtext",
                        "kostmenge",
                        "skonto",
                        "sub_balance",
                        "kind",
                        "payment_type_id",
                    ),
                ),
                Dump(
                    "cash_book",
                    listOf(
                        "id",
                        "shop_id",
                        "name",
                        "is_fiscal",
                        "datev_account",
                        "kost1",
                        "kost2",
                        "close_interval",
                        "is_active",
                        "sort_order",
                        "signing_terminal_id",
                        "created_at",
                    ),
                ),
                Dump(
                    "cash_book_close",
                    listOf(
                        "id",
                        "cash_book_id",
                        "period_start",
                        "period_end",
                        "book_balance",
                        "counted_balance",
                        "difference",
                        "difference_header_id",
                        "closed_by",
                        "closed_at",
                        "notes",
                    ),
                ),
                // ── the fiscal stamps on ecr rows ──
                Dump(
                    "bill",
                    listOf("id", "bill_number", "zbon_id", "tse_transaction_id", "tse_signing_status", "is_training", "deleted_bill_id", "rebooks_bill_id"),
                ),
                Dump("t_order", listOf("id", "zbon_id", "tse_transaction_id", "tse_signing_status")),
                Dump("cancellation", listOf("id", "batch_id", "zbon_id", "tse_transaction_id", "tse_signing_status")),
                Dump("voucher", listOf("id", "zbon_id")),
                Dump("voucher_redeem", listOf("id", "zbon_id")),
                // The session's primary key is `table_session_id`, not `id` (EcrSchema.sq).
                Dump("table_session", listOf("table_session_id", "zbon_id", "completed"), orderBy = "table_session_id"),
                // ── the Eigenbeleg linkage ──
                // N5: `content_hash` and `file_size` are left out, they are of PDF bytes PDFBox writes with a
                // wall-clock `/ID` and dates (the PDF's content is pinned by N4 in the export goldens);
                // `uploaded_at`/`updated_at`/`uploaded_by`/`metadata_json`/OCR/processing are not part of
                // the brief's column list. N6 masks the wall-clock date and the PDF-hash suffix inside
                // `filename`/`file_path` (see GoldenNormalizer).
                Dump("documents", listOf("id", "filename", "file_type", "file_path", "is_active", "media_type"), documentNames = true),
            )
    }
}
