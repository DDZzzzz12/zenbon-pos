package org.example.project.features.fiscalgolden

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.order.data.service.OrderNumberAllocator
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestSql
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The `kassenbuch-writes` goldens of the fiscal characterisation: the Kassenbuch and cash-book writes
 * [FiscalGoldenScenario] does not make, run after it on the scenario clock from `2026-03-04T09:00`
 * through the production services as the scenario's admin on its first till, and what they leave.
 * Recorded on the start code of the writes' move to records, so the move must reproduce every byte.
 *
 * - W1 `getAvailableCash` of both books and `getCashCountExpectation` (`available.json`);
 * - W2 an entry with a seeded receipt (`create.json`), then `unlinkDocument`, `linkDocument` and
 *   `replaceDocument` of it;
 * - W2b a second entry and its correction with a replacement document (`correct.json`);
 * - W2c a backdated entry: a Beleg date past the shop's limit, with its late-booking reason (`backdated.json`);
 * - W3 `reverseTransfer` of the scenario's Ladenkasse→Tresor transfer;
 * - W4 `reverseEmployeeTipPayout` of the scenario's cash tip payout;
 * - W5 a bank/payroll settlement and its storno;
 * - W6 a transfer Tresor→Ladenkasse (its fiscal IN leg signs);
 * - W7 a drawer count 0.20 over;
 * - W8 the Tresor's close 1.00 short.
 *
 * Each reply goes into its own JSON golden; then the rows of the written tables (`rows/<table>.txt`,
 * the columns of [FiscalRowsGoldenTest.DUMPS]), every audit row of the whole run (`audit.txt`) and the
 * device calls from W1 on (`device-calls.txt`), and the arguments of every Eigenbeleg recorded in the
 * whole run, scenario included (`eigenbelege.txt`, through [RecordingKassenbuchDocuments]). The
 * normalizer applies N1 and N2 to every text and N6 to the `documents` dump only, exactly as
 * [FiscalRowsGoldenTest].
 *
 * One value of the run is stamped on the wall clock: the `createdAt` of the `createEntry` reply
 * (`CreateKassenbuchEntryGroupResponseDto`, `Clock.System.now()` in `KassenbuchServiceImpl.createSignedEntry`).
 * Two narrow substitutions in this test's own writer handle it, no normalizer rule:
 * - `create.json` and `backdated.json` leave the reply's top-level `createdAt` key out;
 * - in `audit.txt`, on `CREATE_CASH_BOOK_ENTRY` rows only, the `after_state` (the reply's `toString()`)
 *   has that trailing `createdAt=<instant>` value replaced by [WALL_CLOCK] ([withoutWallClock]); a
 *   landmark pins that W2's row is exactly its reply's `toString()` with that value replaced.
 */
@Tag("testdb")
class FiscalKassenbuchWriteGoldenTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    /**
     * The order-number allocator with its date pinned to [ORDER_NUMBER_DATE]. `OrderNumberAllocator` dates
     * `ORD-yyyyMMdd-N` from the wall clock (`LocalDate::now`), not from the scenario clock, and `audit.txt` keeps the
     * scenario's `CREATE_ORDER` row verbatim; without the pin the golden changes at every midnight.
     */
    private val orderNumberDate = module { single { OrderNumberAllocator(get(), get(), today = { ORDER_NUMBER_DATE }) } }

    @Test
    fun `kassenbuch writes match the goldens`() {
        val eigenbelege = RecordingKassenbuchDocuments()
        FiscalGoldenScenario(docRoot, extraOverrides = listOf(eigenbelege.koinModule(), orderNumberDate)).app { _, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath, result.runDate)
            val callsBefore = result.device.calls().size
            val written = Writes(result).run()

            val texts = linkedMapOf<String, String>()
            texts.putAll(written.replies)
            WRITTEN_TABLES.forEach { table ->
                val dump = FiscalRowsGoldenTest.DUMPS.single { it.table == table }
                texts["rows/$table.txt"] = TableDump.dump(sql, dump.table, dump.columns, dump.orderBy, dump.cell(normalizer, docRoot))
            }
            texts["audit.txt"] = auditDump()
            texts["device-calls.txt"] =
                result.device
                    .log()
                    .lines()
                    .drop(callsBefore)
                    .joinToString("\n")
            texts["eigenbelege.txt"] = eigenbelege.log()

            val normalized = texts.mapValues { (_, text) -> normalizer.normalize(text) }
            val checks = normalized.map { (name, text) -> { GoldenFiles.assertText("$DIR/$name", text) } }
            val landmarks: () -> Unit = { assertLandmarks(written, result.device.calls(), texts.getValue("audit.txt")) }
            GoldenFiles.assertAll(checks + listOf(landmarks))
        }
    }

    /** What Step 2 of the plan's Task 1 asserts from the replies and rows, as base returns them. */
    private fun assertLandmarks(
        written: Written,
        /** Every device call of the run, the scenario's included. */
        calls: List<RecordingTseDevice.DeviceCall>,
        audit: String,
    ) {
        val reversal = written.reversal
        listOf(reversal.fromLegHeaderId, reversal.toLegHeaderId).forEach { id ->
            val row = header(id)
            assertEquals("REVERSAL", row["correction_role"], "W3 leg $id")
            assertEquals(reversal.transferId, row["transfer_id"]?.toString(), "W3 leg $id shares the reply's transfer id")
        }
        assertNotEquals(written.originalTransferId, reversal.transferId, "W3: a fresh transfer id")

        run {
            val id = written.tipReversal.kassenbuchHeaderId!!
            assertEquals(KassenbuchEntryType.CORRECTION_IN.name, header(id)["entry_type"], "W4 entry type")
            val lines = TableDump.dump(sql, "kassenbuch_line_item", listOf("header_id", "kind"), "id").lines().filter { it.startsWith("$id|") }
            assertEquals(listOf("$id|EMPLOYEE_TIP"), lines, "W4: one EMPLOYEE_TIP line")
        }

        assertEquals(2, written.settlementPayoutRows, "W5: two employee_tip_payout rows")
        assertEquals(0, written.settlementHeaders, "W5: no Kassenbuch header")

        val transferCalls = calls.drop(written.callsBeforeTransferIn).take(written.callsOfTransferIn)
        assertEquals(1, transferCalls.count { it.method == "startTransaction" }, "W6 signs exactly one leg: ${transferCalls.map { it.method }}")
        val signed = listOf(written.transferIn.fromLegHeaderId, written.transferIn.toLegHeaderId).filter { id -> header(id)["tse_transaction_id"] != null }
        assertEquals(listOf(written.transferIn.toLegHeaderId), signed, "W6: the IN leg (Ladenkasse) alone is signed")

        AUDITED_OPERATIONS.forEach { operation -> assertTrue("|$operation|" in audit, "audit.txt holds no $operation row") }

        val entryAudit =
            sql.string(
                "SELECT after_state FROM transaction_audit_log WHERE operation = 'CREATE_CASH_BOOK_ENTRY' AND entity_id = ?",
                written.entry.entries
                    .single()
                    .id
                    .toString(),
            )
        assertEquals(withoutWallClock(written.entry.toString()), entryAudit?.let(::withoutWallClock), "W2's audit after_state is its reply's toString()")
        assertEquals(
            "Beleg verspätet eingereicht",
            written.backdated.entries
                .single()
                .let { backdatedReason(it.id) },
            "W2c's late_booking_reason",
        )
    }

    private fun backdatedReason(headerId: Long): String? = header(headerId)["late_booking_reason"] as String?

    /** Kassenbuch header [id], column → value. */
    private fun header(id: Long): Map<String, Any?> = sql.rows("SELECT * FROM kassenbuch_header WHERE id = ?", id).single()

    /** What the writes hand the landmarks besides their replies. */
    private class Written(
        val replies: Map<String, String>,
        val entry: KassenbuchDto.CreateKassenbuchEntryGroupResponseDto,
        val backdated: KassenbuchDto.CreateKassenbuchEntryGroupResponseDto,
        val originalTransferId: String,
        val reversal: CashBookDto.TransferResponseDto,
        val tipReversal: ZBonDto.TipPayoutResponseDto,
        val settlementPayoutRows: Int,
        val settlementHeaders: Int,
        val transferIn: CashBookDto.TransferResponseDto,
        val callsBeforeTransferIn: Int,
        val callsOfTransferIn: Int,
    )

    /** W1–W8 over one scenario [result], in order, each at its own time of the scenario clock. */
    private inner class Writes(
        private val result: FiscalGoldenScenario.Result,
    ) {
        private val kassenbuch = koin<KassenbuchService>()
        private val transfers = koin<CashBookTransferService>()
        private val closes = koin<CashBookCloseService>()
        private val admin = result.adminEmployeeId
        private val device = result.t1DeviceId
        private val replies = linkedMapOf<String, String>()
        private var receipts = 0

        suspend fun run(): Written {
            // W1
            result.clock.at("2026-03-04T09:00")
            val available = linkedMapOf<String, JsonElement>()
            available["getAvailableCash(null)"] = goldenJson.encodeToJsonElement(KassenbuchDto.AvailableCashDto.serializer(), kassenbuch.getAvailableCash(null))
            available["getAvailableCash(tresor)"] =
                goldenJson.encodeToJsonElement(KassenbuchDto.AvailableCashDto.serializer(), kassenbuch.getAvailableCash(result.tresorId))
            available["getCashCountExpectation()"] =
                goldenJson.encodeToJsonElement(KassenbuchDto.CashCountExpectationDto.serializer(), kassenbuch.getCashCountExpectation())
            replies["available.json"] = encode(JsonObject.serializer(), JsonObject(available))

            // W2
            result.clock.at("2026-03-04T09:10")
            val entry =
                kassenbuch.createEntry(
                    admin,
                    device,
                    KassenbuchDto.CreateKassenbuchEntryRequestDto(
                        entryType = KassenbuchEntryType.CASH_DEPOSIT,
                        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = "30.00")),
                        belegtext = "Wechselgeld",
                        belegDatum = today(),
                        documentId = seededReceipt(),
                    ),
                )
            replies["create.json"] = withoutCreatedAt(entry)
            val headerId = entry.entries.single().id
            result.clock.at("2026-03-04T09:15")
            replies["unlink.json"] = detail(kassenbuch.unlinkDocument(admin, device, headerId))
            result.clock.at("2026-03-04T09:20")
            replies["link.json"] = detail(kassenbuch.linkDocument(admin, device, headerId, seededReceipt()))
            result.clock.at("2026-03-04T09:25")
            replies["replace.json"] = detail(kassenbuch.replaceDocument(admin, device, headerId, seededReceipt()))

            // W2b
            result.clock.at("2026-03-04T09:26")
            val toCorrect = kassenbuch.createEntry(admin, device, deposit("15.00", "Wechselgeld Mittag", seededReceipt()))
            result.clock.at("2026-03-04T09:27")
            val correction =
                kassenbuch.createCorrection(
                    admin,
                    device,
                    toCorrect.entries.single().id,
                    KassenbuchDto.CorrectEntryRequestDto(
                        reason = "Betrag falsch erfasst",
                        correctedEntry = deposit("18.00", "Wechselgeld Mittag", documentId = null),
                        replacementDocumentId = seededReceipt(),
                    ),
                )
            replies["correct.json"] = detail(correction)

            // W2c
            result.clock.at("2026-03-04T09:28")
            val backdated =
                kassenbuch.createBackdatedEntry(
                    admin,
                    device,
                    KassenbuchDto.CreateKassenbuchEntryRequestDto(
                        entryType = KassenbuchEntryType.CASH_EXPENSE,
                        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = "8.50")),
                        belegtext = "Porto",
                        belegDatum = "15.01.2026",
                        documentId = seededReceipt(),
                        lateBookingReason = "Beleg verspätet eingereicht",
                    ),
                )
            replies["backdated.json"] = withoutCreatedAt(backdated)

            // W3
            result.clock.at("2026-03-04T09:30")
            val originalTransferId = scenarioTransferId()
            val reversal = transfers.reverseTransfer(admin, device, originalTransferId, "Falsch gebucht")
            replies["reverse-transfer.json"] = encode(CashBookDto.TransferResponseDto.serializer(), reversal)

            // W4
            result.clock.at("2026-03-04T09:40")
            val (payoutHeaderId, anna) = scenarioTipPayout()
            val tipReversal =
                kassenbuch.reverseEmployeeTipPayout(
                    admin,
                    device,
                    result.closing.id,
                    payoutHeaderId,
                    ZBonDto.ReverseTipPayoutRequestDto(reason = "falscher Betrag"),
                )
            replies["reverse-tip-payout.json"] = encode(ZBonDto.TipPayoutResponseDto.serializer(), tipReversal)

            // W5
            val payoutRowsBefore = count("employee_tip_payout")
            val headersBefore = count("kassenbuch_header")
            result.clock.at("2026-03-04T09:50")
            val settlement =
                kassenbuch.payOutEmployeeTip(
                    admin,
                    device,
                    result.closing.id,
                    ZBonDto.CreateTipPayoutRequestDto(employeeId = anna, amount = "1.00", method = TipPayoutMethod.BANK_PAYROLL),
                )
            replies["settle-bank.json"] = encode(ZBonDto.TipPayoutResponseDto.serializer(), settlement)
            result.clock.at("2026-03-04T09:55")
            val settlementReversal =
                kassenbuch.reverseEmployeeTipSettlement(
                    admin,
                    device,
                    result.closing.id,
                    settlement.payoutId!!,
                    ZBonDto.ReverseTipPayoutRequestDto(reason = "doch bar gezahlt"),
                )
            replies["reverse-settlement.json"] = encode(ZBonDto.TipPayoutResponseDto.serializer(), settlementReversal)
            val settlementPayoutRows = count("employee_tip_payout") - payoutRowsBefore
            val settlementHeaders = count("kassenbuch_header") - headersBefore

            // W6
            result.clock.at("2026-03-04T10:00")
            val callsBeforeTransferIn = result.device.calls().size
            val transferIn =
                transfers.createTransfer(
                    admin,
                    device,
                    CashBookDto.CreateTransferRequestDto(result.tresorId, result.ladenkasseId, "10.00", today(), note = "Wechselgeld aus dem Tresor"),
                )
            val callsOfTransferIn = result.device.calls().size - callsBeforeTransferIn
            replies["transfer-in.json"] = encode(CashBookDto.TransferResponseDto.serializer(), transferIn)

            // W7
            result.clock.at("2026-03-04T10:10")
            val expected = BigDecimal(kassenbuch.getCashCountExpectation().expectedCash)
            val cashCount = kassenbuch.recordCashCount(admin, device, KassenbuchDto.CashCountRequestDto(expected.add(BigDecimal("0.20")).toPlainString()))
            replies["cash-count-surplus.json"] = encode(KassenbuchDto.CashCountResponseDto.serializer(), cashCount)

            // W8
            result.clock.at("2026-03-04T10:20")
            val counted = BigDecimal(closes.preview(result.tresorId).bookBalance).subtract(BigDecimal("1.00"))
            replies["close-shortage.json"] =
                try {
                    encode(CashBookDto.CloseResponseDto.serializer(), closes.close(admin, result.tresorId, counted))
                } catch (refusal: PosException) {
                    val body = linkedMapOf("code" to refusal.code.name, "message" to (refusal.message ?: ""))
                    encode(MapSerializer(String.serializer(), String.serializer()), body)
                }

            return Written(
                replies = replies,
                entry = entry,
                backdated = backdated,
                originalTransferId = originalTransferId,
                reversal = reversal,
                tipReversal = tipReversal,
                settlementPayoutRows = settlementPayoutRows.toInt(),
                settlementHeaders = settlementHeaders.toInt(),
                transferIn = transferIn,
                callsBeforeTransferIn = callsBeforeTransferIn,
                callsOfTransferIn = callsOfTransferIn,
            )
        }

        private fun detail(dto: KassenbuchDto.KassenbuchGroupedDetailDto): String = encode(KassenbuchDto.KassenbuchGroupedDetailDto.serializer(), dto)

        /** A `createEntry` reply without its wall-clock `createdAt` key (see the class KDoc). */
        private fun withoutCreatedAt(reply: KassenbuchDto.CreateKassenbuchEntryGroupResponseDto): String {
            val json = goldenJson.encodeToJsonElement(KassenbuchDto.CreateKassenbuchEntryGroupResponseDto.serializer(), reply) as JsonObject
            check("createdAt" in json) { "the createEntry reply has no createdAt any more: $json" }
            return encode(JsonObject.serializer(), JsonObject(json - "createdAt"))
        }

        private fun deposit(
            amount: String,
            text: String,
            documentId: Long?,
        ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
            entryType = KassenbuchEntryType.CASH_DEPOSIT,
            lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = amount)),
            belegtext = text,
            belegDatum = today(),
            documentId = documentId,
        )

        /** The transfer id the scenario's operator Geldtransit (step 6, note "Abschöpfung") gave its two legs. */
        private fun scenarioTransferId(): String =
            sql.string("SELECT transfer_id FROM kassenbuch_header WHERE nachricht = 'Abschöpfung' AND entry_type = ?", KassenbuchEntryType.CASH_TRANSFER_OUT)!!

        /** The Kassenbuch header of the scenario's cash tip payout (step 10) and the employee it paid. */
        private fun scenarioTipPayout(): Pair<Long, String> {
            val row = sql.rows("SELECT kassenbuch_header_id, employee_id FROM employee_tip_payout").single()
            return (row.getValue("kassenbuch_header_id") as Number).toLong() to row.getValue("employee_id").toString()
        }

        /** A receipt as an upload leaves it: a file under the document root plus its row, on the scenario clock. */
        private fun seededReceipt(): Long {
            receipts += 1
            val name = "write-beleg-$receipts.pdf"
            val relative = "2026/03/$name"
            val bytes = "%PDF-1.4 $name".toByteArray()
            File(docRoot, relative).apply {
                parentFile.mkdirs()
                writeBytes(bytes)
            }
            return result.seed.document(
                NewDocument(
                    filename = name,
                    fileType = "RECEIPT",
                    filePath = relative,
                    fileSize = bytes.size.toLong(),
                    uploadedAt = currentTimeStamp(),
                    uploadedBy = result.seed.employeeByUsername("admin").id,
                    contentHash = "golden-$name",
                    mediaType = "application/pdf",
                ),
            )
        }

        private fun count(table: String): Long = sql.long("SELECT count(*) FROM $table")

        @Suppress("DEPRECATION")
        private fun today(): String = currentTimeStamp().date.let { "%02d.%02d.%04d".format(it.dayOfMonth, it.monthNumber, it.year) }
    }

    /**
     * Every `transaction_audit_log` row, then every `entry_log` row, of the whole run, by id, with every
     * column the audit writer sets; a `CREATE_CASH_BOOK_ENTRY` row's `after_state` through [withoutWallClock].
     */
    private fun auditDump(): String =
        TableDump.dump(sql, "transaction_audit_log", AUDIT_COLUMNS, "id") { column, value, row ->
            if (column == "after_state" && row["operation"] == "CREATE_CASH_BOOK_ENTRY") withoutWallClock(value) else value
        } + TableDump.dump(sql, "entry_log", ENTRY_LOG_COLUMNS, "id")

    /**
     * [text], a `CreateKassenbuchEntryGroupResponseDto.toString()`, with its last field's value, the
     * wall-clock `createdAt` instant, replaced by [WALL_CLOCK]. Fails when that field is not there or is
     * no instant, so a change of the reply's shape shows instead of passing unmasked.
     */
    private fun withoutWallClock(text: String): String {
        val match = GROUP_CREATED_AT.find(text) ?: error("no trailing createdAt=<instant> in a CREATE_CASH_BOOK_ENTRY after_state: $text")
        val stamp = match.groups[1]!!
        Instant.parse(stamp.value)
        return text.replaceRange(stamp.range, WALL_CLOCK)
    }

    private fun <T> encode(
        serializer: KSerializer<T>,
        value: T,
    ): String = goldenJson.encodeToString(serializer, value) + "\n"

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    private companion object {
        const val DIR = "kassenbuch-writes"

        /** What [withoutWallClock] writes in place of the reply's wall-clock `createdAt`. */
        const val WALL_CLOCK = "<wall-clock>"

        /**
         * The date the order numbers carry: the day `audit.txt` was recorded (2026-11-15), because the scenario
         * clock runs in March 2026 and the allocator never read it. Fixed so the golden stays byte-identical.
         */
        val ORDER_NUMBER_DATE: LocalDate = LocalDate.of(2026, 11, 15)

        /** The `createdAt` closing a `CreateKassenbuchEntryGroupResponseDto.toString()`: its last field. */
        val GROUP_CREATED_AT = Regex(", createdAt=([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+Z)\\)$")

        /** The tables the writes touch, dumped with [FiscalRowsGoldenTest.DUMPS]' columns and order. */
        val WRITTEN_TABLES =
            listOf(
                "kassenbuch_header",
                "kassenbuch_line_item",
                "documents",
                "employee_tip_payout",
                "cash_book_close",
                "tse_transaction",
                "tse_signing_queue",
            )

        val AUDIT_COLUMNS =
            listOf(
                "id",
                "transaction_id",
                "employee_id",
                "employee_number",
                "authorization_type",
                "authorizing_manager_id",
                "authorizing_manager_name",
                "operation",
                "entity_type",
                "entity_id",
                "entity_name",
                "before_state",
                "after_state",
                "changes_summary",
                "device_id",
                "ip_address",
                "reason",
                "amount_impact",
                "currency_code",
                "metadata",
                "timestamp",
                "fiscal_record_id",
                "trace_id",
                "created_at",
            )

        val ENTRY_LOG_COLUMNS = listOf("id", "type", "operation", "entity_id", "entity_name", "message", "employee_id", "created_at")

        val AUDITED_OPERATIONS =
            listOf(
                "CREATE_CASH_TRANSFER",
                "REVERSE_CASH_TRANSFER",
                "PAY_OUT_EMPLOYEE_TIP",
                "REVERSE_EMPLOYEE_TIP_PAYOUT",
                "SETTLE_EMPLOYEE_TIP_BANK_PAYROLL",
                "REVERSE_EMPLOYEE_TIP_SETTLEMENT",
                "LINK_CASH_BOOK_DOCUMENT",
                "REPLACE_CASH_BOOK_DOCUMENT",
                "UNLINK_CASH_BOOK_DOCUMENT",
                "CREATE_CASH_BOOK_ENTRY",
                "CORRECT_CASH_BOOK_ENTRY",
            )

        val goldenJson =
            Json {
                prettyPrint = true
                encodeDefaults = true
            }
    }
}
