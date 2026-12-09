package org.example.project.features.bank

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.features.bank.domain.service.BankAccountService
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.testutils.Snapshots
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.documentRow
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal

/**
 * Pins the exact JSON of every statement read a client sees, on seeded rows that reach the corners
 * nothing else pins together: the period order (`period_start` then `statement_date`, NULLs first,
 * then id), a continuity break, an overlap pointer, an unassigned statement, scale-4 entry amounts
 * (`12.5000`, `0.0100`) next to scale-2 page amounts (`12.50`), `open_amount` set and NULL, a
 * duplicate pointer, a value-date tie across a page boundary, and a blank entry currency.
 *
 * Rows are written as row inserts (`TestRowWriter`) at fixed timestamps on TestDb, the documents through
 * `DocumentRecordRepository`; the services come from the running
 * application's Koin, so moving their implementation does not touch this file. Ids are replaced by
 * labels (`A1`, `D2`, `S3`, `T4`) by key, so the snapshot holds only what the reads decided.
 *
 * Recorded on today's Exposed reads and never re-recorded while they move. A diff is a defect in the
 * code, not in the snapshot.
 */
@Tag("testdb")
@DisplayName("Statement responses (characterisation)")
class StatementReadsCharacterisationTest {
    private val json = Json { encodeDefaults = true }

    private val stamp = LocalDateTime(2026, 3, 1, 10, 0)

    private fun day(
        month: Int,
        day: Int,
    ) = LocalDateTime(2026, month, day, 0, 0)

    private class Seed(
        val account: Long,
        val statements: List<Long>,
        val transactions: List<Long>,
        val documents: List<Long>,
    )

    @Suppress("LongParameterList")
    private fun TestSeed.statement(
        account: Long?,
        source: Long?,
        number: String?,
        statementDate: LocalDateTime?,
        period: Pair<LocalDateTime, LocalDateTime>?,
        opening: String?,
        closing: String?,
        overlapping: Long? = null,
        iban: String = OWN_IBAN,
    ): Long =
        rows.insert(
            "bank_statement",
            "source_document_id" to source,
            "bank_account_id" to account,
            "format" to "camt053",
            "account_iban" to iban,
            "account_bic" to "COBADEFFXXX",
            "bank_name" to "Commerzbank",
            "statement_number" to number,
            "statement_date" to statementDate,
            "period_start" to period?.first,
            "period_end" to period?.second,
            "opening_balance" to opening?.let(::BigDecimal),
            "closing_balance" to closing?.let(::BigDecimal),
            "overlapping_statement_id" to overlapping,
            "created_at" to stamp,
        )

    @Suppress("LongParameterList")
    private fun TestSeed.entry(
        statement: Long,
        amount: String,
        valueDate: LocalDateTime,
        creditDebit: String = "CREDIT",
        openAmount: String? = null,
        currency: String = "EUR",
        unstructured: String? = "Rechnung $amount",
        structured: String? = null,
        duplicateOf: Long? = null,
    ): Long =
        rows.insert(
            "bank_statement_transaction",
            "statement_id" to statement,
            "booking_date" to valueDate,
            "value_date" to valueDate,
            "amount" to BigDecimal(amount),
            "currency" to currency,
            "credit_debit" to creditDebit,
            "status" to "BOOK",
            "bank_tx_domain" to "PMNT",
            "bank_tx_family" to "RCDT",
            "bank_tx_subfamily" to "ESCT",
            "account_servicer_reference" to "REF-$amount",
            "end_to_end_id" to "E2E-$amount",
            "counterparty_name" to "Kunde $amount",
            "counterparty_iban" to "DE02120300000000202051",
            "counterparty_bic" to "BYLADEM1001",
            "remittance_unstructured" to unstructured,
            "remittance_structured_ref" to structured,
            "raw_entry" to "<Ntry>$amount</Ntry>",
            "open_amount" to openAmount?.let(::BigDecimal),
            "duplicate_of_transaction_id" to duplicateOf,
        )

    private fun seed(seed: TestSeed): Seed =
        with(seed) {
            val shopId = firstShop().shopId
            val account =
                rows.insert(
                    "bank_account",
                    "shop_id" to shopId,
                    "iban" to OWN_IBAN,
                    "bic" to "COBADEFFXXX",
                    "bank_name" to "Commerzbank",
                    "account_holder" to "Test Company",
                    "ledger_account" to "1200",
                    "created_at" to stamp,
                )
            val uploader = employeeByUsername("admin").id
            val documents =
                listOf("auszug-januar.xml", "auszug-nachtrag.xml").map { name ->
                    documentRow(
                        filename = name,
                        uploadedBy = uploader,
                        fileType = "BANK_STATEMENT",
                        filePath = "/nonexistent/$name",
                        fileSize = 10L,
                        uploadedAt = stamp,
                        contentHash = "hash-$name",
                        ocrText = null,
                    )
                }
            val s1 = statement(account, documents[0], "1", day(1, 31), day(1, 1) to day(1, 31), "100.0000", "150.5000")
            val s2 = statement(account, null, "2", day(2, 28), null, "999.0000", "1000.0000")
            val s3 = statement(account, null, null, null, null, null, null)
            val s4 = statement(account, documents[1], "1a", day(2, 15), day(1, 15) to day(2, 15), "120.0000", "130.0000", overlapping = s1)
            val s5 = statement(null, null, "7", day(3, 31), null, "1.0000", "2.0000", iban = "DE44500105175407324931")

            val t1 = entry(s1, "12.5000", day(1, 10))
            val t2 = entry(s1, "0.0100", day(1, 10), creditDebit = "DEBIT", openAmount = "0.0000")
            val t3 = entry(s1, "30.0000", day(1, 5), openAmount = "5.2500", currency = "")
            val t4 = entry(s1, "7.0000", day(1, 10), unstructured = null, structured = "RF18539007547034")
            val t5 = entry(s4, "12.5000", day(1, 10), duplicateOf = t1)
            val t6 = entry(s4, "2.0000", day(2, 1), creditDebit = "DEBIT")
            val t7 = entry(s2, "1.0000", day(2, 20))
            Seed(account, listOf(s1, s2, s3, s4, s5), listOf(t1, t2, t3, t4, t5, t6, t7), documents)
        }

    @Test
    fun `statement responses keep their bytes`() =
        testDbApp(setupData = {
            it.seed.shop()
            it.seed.admin()
        }) { _, db ->
            val seed = seed(db.seed)
            val (s1, _, _, s4, _) = seed.statements
            val accounts: BankAccountService = GlobalContext.get().get()
            val documents: DocumentManagementService = GlobalContext.get().get()
            val labels = Labels(seed)

            val lines =
                listOf(
                    "list|" + labels.render(json.encodeToJsonElement(accounts.list()), idKind = "A"),
                    "get|" + labels.render(json.encodeToJsonElement(accounts.get(seed.account)), idKind = "A"),
                    "statementsFor|" + labels.render(json.encodeToJsonElement(accounts.statementsFor(seed.account)), idKind = "A"),
                    "statementTransactions S1 0..2|" +
                        labels.render(json.encodeToJsonElement(accounts.statementTransactions(seed.account, s1, limit = 2, offset = 0)), "A"),
                    "statementTransactions S1 2..4|" +
                        labels.render(json.encodeToJsonElement(accounts.statementTransactions(seed.account, s1, limit = 2, offset = 2)), "A"),
                    "statementTransactions S4|" +
                        labels.render(json.encodeToJsonElement(accounts.statementTransactions(seed.account, s4, limit = 10, offset = 0)), "A"),
                    "getDocumentById D1 bankStatementMetadata|" +
                        labels.render(json.encodeToJsonElement(documents.getDocumentById(seed.documents[0]).bankStatementMetadata), "D"),
                    "getDocumentById D2 bankStatementMetadata|" +
                        labels.render(json.encodeToJsonElement(documents.getDocumentById(seed.documents[1]).bankStatementMetadata), "D"),
                    "searchDocuments BANK_STATEMENT|" +
                        searchColumns(documents.searchDocuments(DocumentDto.DocumentSearchFilterDto(fileType = "BANK_STATEMENT")), labels),
                )

            Snapshots.assertMatches("statement-reads.snapshot.txt", lines)
        }

    /**
     * Only the statement's list columns and the total: the rest of a list item belongs to other
     * features (links, allocations, the uploader), and pinning it here would force a re-record for
     * changes this class is not about.
     */
    private fun searchColumns(
        response: DocumentDto.DocumentListResponseDto,
        labels: Labels,
    ): String {
        val items =
            response.items.map { item ->
                buildJsonObject {
                    put("id", item.id)
                    put("fileType", item.fileType)
                    put("statementDate", item.statementDate)
                    put("closingBalance", item.closingBalance)
                    put("bankName", item.bankName)
                }
            }
        val trimmed =
            buildJsonObject {
                put("items", JsonArray(items))
                put("total", response.total)
            }
        return labels.render(trimmed, idKind = "D")
    }

    /**
     * Replaces ids by labels, chosen by key: `id` takes the kind of the object the call returns, the
     * other id keys name their kind. An id outside the seed renders as `?<id>`, so a stray row shows.
     */
    private class Labels(
        seed: Seed,
    ) {
        private val byKind =
            mapOf(
                "A" to mapOf(seed.account to "A1"),
                "S" to seed.statements.withIndex().associate { (i, id) -> id to "S${i + 1}" },
                "T" to seed.transactions.withIndex().associate { (i, id) -> id to "T${i + 1}" },
                "D" to seed.documents.withIndex().associate { (i, id) -> id to "D${i + 1}" },
            )

        private val kindOfKey =
            mapOf(
                "bankAccountId" to "A",
                "statementId" to "S",
                "overlappingStatementId" to "S",
                "continuityBreaks" to "S",
                "transactionId" to "T",
                "duplicateOfTransactionId" to "T",
                "sourceDocumentId" to "D",
            )

        fun render(
            element: JsonElement,
            idKind: String,
        ): String = relabel(element, kind = null, idKind = idKind).toString()

        private fun relabel(
            element: JsonElement,
            kind: String?,
            idKind: String,
        ): JsonElement =
            when (element) {
                is JsonObject ->
                    JsonObject(
                        element.mapValues { (key, value) ->
                            relabel(value, kind = if (key == "id") idKind else kindOfKey[key], idKind = idKind)
                        },
                    )
                is JsonArray -> JsonArray(element.map { relabel(it, kind, idKind) })
                is JsonPrimitive -> {
                    val id = element.longOrNull
                    if (kind == null || id == null || element.isString) {
                        element
                    } else {
                        JsonPrimitive(byKind.getValue(kind)[id] ?: "?$id")
                    }
                }
            }
    }

    private companion object {
        const val OWN_IBAN = "DE89370400440532013000"
    }
}
