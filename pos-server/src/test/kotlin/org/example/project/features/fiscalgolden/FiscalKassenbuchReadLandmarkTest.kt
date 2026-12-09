package org.example.project.features.fiscalgolden

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.Transactor
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.asDbBoolean
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import java.io.File
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Read paths of fiscal slice 3 the `kassenbuch-reads` goldens do not reach, pinned with their
 * base-code outputs over one run of [FiscalGoldenScenario] at `2026-03-04T08:00`:
 *
 * - the document delete guard refusing a Beleg a Kassenbuch entry holds, and the row afterwards;
 * - the wire scale of `kostmenge` and `skonto`, and an entry without a document at exactly
 *   `2026-03-04T00:00:00`, a day edge of every date filter. The scenario books neither, so the test
 *   adds one header row with one line through the tables after the scenario ([addUndocumentedEntry]);
 * - the tip payout's `fiscal_record_id` (what `signedTseTransactionId` returns), the monthly close's
 *   `countUndocumentedInWindow`, the batched document search and the close preview's refusals.
 *
 * Every observation goes into one ordered map compared in one assertion, so a difference shows all
 * of them at once.
 */
@Tag("testdb")
class FiscalKassenbuchReadLandmarkTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    @Test
    fun `base-code read landmarks`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            sql = result.sql
            val observed = linkedMapOf<String, String>()
            tipPayoutRecord(observed)
            documentSearch(observed)
            closePreviewRefusals(observed)
            val entry = addUndocumentedEntry(result.seed, result.adminEmployeeId)
            observed["fixture header id"] = entry.toString()
            undocumentedEntryReads(entry, observed)
            dayEdges(observed)
            deleteGuard(observed)

            assertEquals(EXPECTED, observed)
        }

    /** What `signedTseTransactionId` handed the tip payout's audit row, next to the header's own link. */
    private fun tipPayoutRecord(observed: MutableMap<String, String>) {
        val row = sql.rows("SELECT entity_id, fiscal_record_id FROM transaction_audit_log WHERE operation = 'PAY_OUT_EMPLOYEE_TIP'").single()
        val headerId = (row.getValue("entity_id") as String).toLong()
        val header = sql.rows("SELECT tse_transaction_id FROM kassenbuch_header WHERE id = ?", headerId).single()
        observed["tip payout audit entity_id"] = row.getValue("entity_id") as String
        observed["tip payout audit fiscal_record_id"] = row["fiscal_record_id"].toString()
        observed["tip payout header tse_transaction_id"] = header["tse_transaction_id"].toString()
    }

    /** The batched list path: per item its id, file type, links and Kassenbuch link (`DocumentViewLoader`). */
    private suspend fun documentSearch(observed: MutableMap<String, String>) {
        val page = koin<DocumentManagementService>().searchDocuments(DocumentDto.DocumentSearchFilterDto(limit = 100))
        observed["search total/hasMore"] = "${page.total}/${page.hasMore}"
        observed["search items"] =
            page.items.joinToString(" ") { "${it.id}:${it.fileType}:${it.linkCount}:${it.linkedKassenbuchIds}:${it.hasInvoice}" }
    }

    private suspend fun closePreviewRefusals(observed: MutableMap<String, String>) {
        val closes = koin<CashBookCloseService>()
        listOf(2L, 999L).forEach { book ->
            observed["close preview $book"] =
                try {
                    "accepted ${closes.preview(book)}"
                } catch (refusal: PosException) {
                    "${refusal.code.name} ${refusal.httpStatus.value} ${refusal.message}"
                }
        }
    }

    /**
     * One header on the fiscal Ladenkasse (book 2) at `2026-03-04T00:00:00`, with no linked document,
     * and one line carrying `kostmenge` 1 and `skonto` 2.5, written through the row builder after the
     * scenario so no other golden sees it (no writer books an unsigned, undocumented fiscal entry). The
     * balances continue the book's last row (47.0000).
     */
    private fun addUndocumentedEntry(
        seed: TestSeed,
        employeeId: String,
    ): Long {
        val header =
            seed.rows.insert(
                "kassenbuch_header",
                "shop_id" to 1L,
                "cash_book_id" to 2L,
                "employee_id" to UUID.fromString(employeeId),
                "entry_type" to KassenbuchEntryType.CASH_DEPOSIT,
                "beleg_nr" to "2026-03-0019",
                "beleg_datum" to "04.03.2026",
                "belegtext" to "Ohne Beleg",
                "total_amount" to BigDecimal("10"),
                "current_balance" to BigDecimal("57"),
                "tse_signing_status" to TseSigningStatus.NOT_APPLICABLE,
                "created_at" to LocalDateTime.parse("2026-03-04T00:00:00"),
            )
        seed.rows.insert(
            "kassenbuch_line_item",
            "header_id" to header,
            "line_number" to 0,
            "vorz_betrag" to BigDecimal("10"),
            "ust_satz" to "0",
            "kostmenge" to BigDecimal("1"),
            "skonto" to BigDecimal("2.5"),
            "sub_balance" to BigDecimal("57"),
            "kind" to KassenbuchLineKind.STANDARD,
        )
        return header
    }

    /** The scale of `kostmenge`/`skonto` (and the amounts) on every DTO that carries the new line. */
    private suspend fun undocumentedEntryReads(
        entry: Long,
        observed: MutableMap<String, String>,
    ) {
        val kassenbuch = koin<KassenbuchService>()
        val response = kassenbuch.getEntryById(entry)
        observed["entry kostmenge/skonto/vorzBetrag/currentBalance"] =
            "${response.kostmenge}/${response.skonto}/${response.vorzBetrag}/${response.currentBalance}"
        val detail = kassenbuch.getGroupedEntryDetail(entry)
        observed["detail lines"] = detail.lineItems.joinToString(" ") { json.encodeToString(KassenbuchDto.KassenbuchLineItemDetailDto.serializer(), it) }
        observed["detail linked"] = "${detail.hasLinkedDocuments}/${detail.linkedDocumentCount}/${detail.linkedDocument}"
        val summary = kassenbuch.getEntryHistory("2026-03-04", "2026-03-04", false, null).single { it.headerId == entry }
        observed["summary lines"] = summary.lineItems.joinToString(" ") { json.encodeToString(KassenbuchDto.KassenbuchEntryLineItemDto.serializer(), it) }
    }

    /** Which date filters take an entry stamped exactly at midnight, and which leave it out. */
    private suspend fun dayEdges(observed: MutableMap<String, String>) {
        val kassenbuch = koin<KassenbuchService>()

        suspend fun history(
            from: String,
            to: String,
            unlinked: Boolean = false,
        ) = kassenbuch.getEntryHistory(from, to, unlinked, null).map { it.headerId }

        observed["history unlinked 03-01..03-31"] = history("2026-03-01", "2026-03-31", unlinked = true).toString()
        observed["history 03-03..03-03"] = history("2026-03-03", "2026-03-03").toString()
        observed["history 03-04..03-04"] = history("2026-03-04", "2026-03-04").toString()
        observed["history 03-03..03-04"] = history("2026-03-03", "2026-03-04").toString()
        observed["recent 2"] = kassenbuch.getRecentEntries(2, null).map { it.headerId }.toString()
        observed["balance at 03-04T00:00"] = kassenbuch.getFiscalBookBalanceAt(LocalDateTime.parse("2026-03-04T00:00")).toPlainString()
        observed["balance at 03-04T00:00:01"] = kassenbuch.getFiscalBookBalanceAt(LocalDateTime.parse("2026-03-04T00:00:01")).toPlainString()
        observed["current balance fiscal"] = kassenbuch.getCurrentBalance(null)
        listOf("2026-03-03T00:00" to "2026-03-04T00:00", "2026-03-04T00:00" to "2026-03-05T00:00").forEach { (start, end) ->
            val window = kassenbuch.findFiscalBookEntriesInWindow(LocalDateTime.parse(start), LocalDateTime.parse(end))
            observed["window $start..$end"] = window.map { it.header.id }.toString()
            observed["undocumented $start..$end"] =
                koin<Transactor>()
                    .run { koin<KassenbuchRecordRepository>().countUndocumentedInWindow(LocalDateTime.parse(start), LocalDateTime.parse(end)) }
                    .toString()
        }
    }

    /** `deleteDocument` on a Beleg a Kassenbuch entry holds: the refusal, then the document row and the link. */
    private suspend fun deleteGuard(observed: MutableMap<String, String>) {
        observed["delete document 1"] =
            try {
                koin<DocumentManagementService>().deleteDocument(1L)
                "deleted"
            } catch (refusal: PosException) {
                "${refusal.code.name} ${refusal.httpStatus.value} ${refusal.message}"
            }
        observed["document 1 after: is_active"] =
            sql
                .rows("SELECT is_active FROM documents WHERE id = 1")
                .single()["is_active"]
                .asDbBoolean()
                .toString()
        observed["document 1 after: linked by header"] = sql.longs("SELECT id FROM kassenbuch_header WHERE linked_document_id = 1").toString()
    }

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    private companion object {
        val json = Json { encodeDefaults = true }

        /**
         * The base-code outputs. `kostmenge`/`skonto` come back at the column scale (`1.0000`, `2.50`)
         * although the row was written as `1` and `2.5`. The entry at `2026-03-04T00:00:00` is in the
         * history of 03-04 and not of 03-03, in the window that starts at that midnight and not the one
         * that ends there, and out of `getFiscalBookBalanceAt` at that instant (strictly before).
         */
        val EXPECTED =
            linkedMapOf(
                "tip payout audit entity_id" to "20",
                "tip payout audit fiscal_record_id" to "33",
                "tip payout header tse_transaction_id" to "33",
                "search total/hasMore" to "21/false",
                "search items" to
                    listOf(
                        "21:EIGENBELEG:1:[20]:false",
                        "19:ZBON_REPORT:1:[16]:false",
                        "18:EIGENBELEG:1:[18]:false",
                        "17:EIGENBELEG:1:[17]:false",
                        "15:EIGENBELEG:1:[14]:false",
                        "14:EIGENBELEG:1:[13]:false",
                        "13:EIGENBELEG:1:[12]:false",
                        "12:RECEIPT:1:[11]:false",
                        "11:EIGENBELEG:1:[10]:false",
                        "20:RECEIPT:1:[19]:false",
                        "16:RECEIPT:1:[15]:false",
                        "10:RECEIPT:0:[]:false",
                        "9:RECEIPT:1:[9]:false",
                        "8:RECEIPT:1:[8]:false",
                        "7:RECEIPT:1:[7]:false",
                        "6:RECEIPT:1:[6]:false",
                        "5:RECEIPT:1:[5]:false",
                        "4:RECEIPT:1:[4]:false",
                        "3:RECEIPT:1:[3]:false",
                        "2:RECEIPT:1:[2]:false",
                        "1:RECEIPT:1:[1]:false",
                    ).joinToString(" "),
                "close preview 2" to "VALIDATION_FAILED 422 'Ladenkasse' is the fiscal Ladenkasse — it is closed by the Z-Bon, not a Kassensturz",
                "close preview 999" to "RESOURCE_NOT_FOUND 404 Cash book with id=999 not found",
                "fixture header id" to "21",
                "entry kostmenge/skonto/vorzBetrag/currentBalance" to "1.0000/2.50/10.00/57.00",
                "detail lines" to
                    """{"id":31,"lineNumber":0,"vorzBetrag":"10.00","ustSatz":"0","belegtext":null,"kostmenge":"1.0000",""" +
                    """"skonto":"2.50","subBalance":"57.00","kind":"STANDARD","paymentTypeName":null,""" +
                    """"datevExportLine":"EUR;+10,00;2026-03-0019;04.03.2026;Ohne Beleg;0;;;;;1.0000;2.50;"}""",
                "detail linked" to "false/0/null",
                "summary lines" to """{"id":31,"vorzBetrag":"10.00","ustSatz":"0","belegtext":"Ohne Beleg","kind":"STANDARD","paymentTypeName":null}""",
                "history unlinked 03-01..03-31" to "[21]",
                "history 03-03..03-03" to "[20, 19]",
                "history 03-04..03-04" to "[21]",
                "history 03-03..03-04" to "[21, 20, 19]",
                "recent 2" to "[21, 20]",
                "balance at 03-04T00:00" to "47.0000",
                "balance at 03-04T00:00:01" to "57.0000",
                "current balance fiscal" to "57.00",
                "window 2026-03-03T00:00..2026-03-04T00:00" to "[19, 20]",
                "undocumented 2026-03-03T00:00..2026-03-04T00:00" to "0",
                "window 2026-03-04T00:00..2026-03-05T00:00" to "[21]",
                "undocumented 2026-03-04T00:00..2026-03-05T00:00" to "1",
                "delete document 1" to "DELETE_HAS_REFERENCES 409 Document is referenced by KassenbuchHeader and cannot be deleted",
                "document 1 after: is_active" to "true",
                "document 1 after: linked by header" to "[1]",
            )
    }
}
