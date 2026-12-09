package org.example.project.features.matching

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.scheduler.domain.service.ScheduledJobExecutor
import org.example.project.testutils.Snapshots
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.AccountingTables
import org.example.project.testutils.seed.accounting.AllocationRows
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.qualifier.named
import java.math.BigDecimal

/**
 * Pins what the nightly reversal sweep does, end to end through the scheduler's executor as Koin
 * builds it: which allocations it voids, the residuals it restores, the reversals it stamps, the
 * audit rows it writes and the result line it reports — on two consecutive runs.
 *
 * The seed covers each way a reversal is paired (by end-to-end id, by the unidentified counterpart
 * rule), a reversed entry carrying two allocations (one invoice, one instalment target), a reversal
 * with nothing to undo (stamped, nothing voided), a reversal on an unassigned statement (left
 * unswept), and an allocation on an entry nobody reversed (kept). Rows are written with raw table
 * inserts; ids are replaced by their seed labels. Audit rows are sorted by allocation, because today's
 * sweep voids in heap order.
 *
 * Recorded on today's code and never re-recorded while the sweep moves. A diff is a defect in the
 * code, not in the snapshot. Step 5 S4p moved it from H2 and Exposed to TestDb: the state is read with plain SQL
 * and rendered line for line as before, so the snapshot file is the same bytes.
 */
@Tag("testdb")
@DisplayName("Reversal sweep through the scheduler (characterisation)")
class ReversalSweepCharacterisationTest {
    private val stamp = LocalDateTime(2026, 3, 1, 10, 0)

    private val labels = mutableMapOf<String, MutableMap<Long, String>>()

    private fun label(
        kind: String,
        id: Long,
    ): String = labels[kind]?.get(id) ?: "?$id"

    private fun remember(
        kind: String,
        name: String,
        id: Long,
    ): Long {
        labels.getOrPut(kind) { mutableMapOf() }[id] = name
        return id
    }

    private fun statement(
        fx: AccountingTables,
        account: Long?,
    ): Long =
        fx.statements
            .insert {
                bankAccountId = account
                accountIban = "DE89370400440532013000"
                createdAt = stamp
            }.id

    @Suppress("LongParameterList")
    private fun entry(
        fx: AccountingTables,
        name: String,
        statement: Long,
        amount: String,
        day: Int,
        creditDebit: String,
        reversal: Boolean,
        endToEndId: String? = null,
        openAmount: String? = null,
    ): Long =
        remember(
            "T",
            name,
            fx.transactions
                .insert {
                    statementId = statement
                    bookingDate = LocalDateTime(2026, 3, day, 0, 0)
                    valueDate = LocalDateTime(2026, 3, day, 0, 0)
                    this.amount = BigDecimal(amount)
                    this.creditDebit = creditDebit
                    this.endToEndId = endToEndId
                    counterpartyIban = "DE02120300000000202051"
                    reversalIndicator = reversal
                    this.openAmount = openAmount?.let(::BigDecimal)
                }.id,
        )

    private fun invoice(
        fx: AccountingTables,
        name: String,
        gross: String,
    ): Long =
        remember(
            "I",
            name,
            fx.invoices
                .insert {
                    invoiceNumber = "RE-$name"
                    taxInclusiveTotal = BigDecimal(gross)
                    openAmount = BigDecimal("0.0000")
                    createdAt = stamp
                }.id,
        )

    private fun instalment(
        fx: AccountingTables,
        shopId: Long,
        name: String,
    ): Long {
        val contract =
            fx.contracts.insert {
                this.shopId = shopId
                this.name = "Miete"
                interval = "MONTHLY"
                dueDay = 1
                startDate = LocalDateTime(2026, 1, 1, 0, 0)
                expectedAmount = BigDecimal("50.0000")
                createdAt = stamp
            }
        return remember(
            "K",
            name,
            fx.instalments
                .insert {
                    contractId = contract.id
                    dueDate = LocalDateTime(2026, 3, 1, 0, 0)
                    expectedAmount = BigDecimal("50.0000")
                    openAmount = BigDecimal("0.0000")
                    createdAt = stamp
                }.id,
        )
    }

    private fun allocation(
        alloc: AllocationRows,
        name: String,
        bankTransactionId: Long,
        amount: String,
        invoiceId: Long? = null,
        instalmentId: Long? = null,
    ): Long =
        remember(
            "P",
            name,
            alloc.insert(
                sourceKind = AllocationSourceKind.BANK_TRANSACTION.name,
                targetKind = if (invoiceId != null) AllocationTargetKind.INVOICE.name else AllocationTargetKind.CONTRACT_INSTALMENT.name,
                amount = BigDecimal(amount),
                matchedBy = AllocationMatchedBy.MANUAL.name,
                bankTransactionId = bankTransactionId,
                invoiceId = invoiceId,
                contractInstalmentId = instalmentId,
                createdAt = stamp,
                createdBy = "admin",
            ),
        )

    private fun seed(db: TestDbScope) {
        val fx = AccountingTables(db.engine)
        val alloc = AllocationRows(db.seed)
        val shopId = db.seed.shop().shopId
        val account =
            fx.bankAccounts.insert {
                this.shopId = shopId
                iban = "DE89370400440532013000"
                createdAt = stamp
            }
        val assigned = statement(fx, account.id)
        val unassigned = statement(fx, null)

        val i1 = invoice(fx, "I1", "60.0000")
        val i2 = invoice(fx, "I2", "30.0000")
        val k1 = instalment(fx, shopId, "K1")

        // Paired by end-to-end id; carries an invoice and an instalment allocation.
        val d1 = entry(fx, "D1", assigned, "110.0000", day = 10, creditDebit = "DEBIT", reversal = false, endToEndId = "E2E-1", openAmount = "0.0000")
        entry(fx, "R1", assigned, "110.0000", day = 12, creditDebit = "CREDIT", reversal = true, endToEndId = "E2E-1")
        allocation(alloc, "P1", d1, "60.0000", invoiceId = i1)
        allocation(alloc, "P2", d1, "50.0000", instalmentId = k1)
        // Paired by the unidentified counterpart rule (same IBAN and amount, opposite direction).
        val d2 = entry(fx, "D2", assigned, "30.0000", day = 5, creditDebit = "DEBIT", reversal = false, openAmount = "0.0000")
        entry(fx, "R2", assigned, "30.0000", day = 7, creditDebit = "CREDIT", reversal = true)
        allocation(alloc, "P3", d2, "30.0000", invoiceId = i2)
        // Nobody reversed it: its allocation stays.
        val d3 = entry(fx, "D3", assigned, "17.0000", day = 9, creditDebit = "DEBIT", reversal = false, endToEndId = "E2E-3", openAmount = "0.0000")
        allocation(alloc, "P4", d3, "17.0000", invoiceId = invoice(fx, "I3", "17.0000"))
        // A reversal with no counterpart: stamped, nothing voided.
        entry(fx, "R3", assigned, "99.0000", day = 14, creditDebit = "CREDIT", reversal = true, endToEndId = "E2E-NONE")
        // A reversal on an unassigned statement: not swept at all.
        entry(fx, "R4", unassigned, "110.0000", day = 12, creditDebit = "CREDIT", reversal = true, endToEndId = "E2E-1")
    }

    @Test
    fun `the sweep voids the reversed entries' allocations, restores their residuals, stamps and audits`() =
        testDbApp(setupData = { db -> seed(db) }) { _, db ->
            val executor = GlobalContext.get().get<ScheduledJobExecutor>(named("reversalSweepExecutor"))

            val first = executor.execute("{}")
            val second = executor.execute("{}")

            val lines = listOf("run 1|$first", "run 2|$second") + stateLines(db)
            Snapshots.assertMatches("reversal-sweep.snapshot.txt", lines)
        }

    private fun Any?.text(): String? = this?.toString()

    private fun Any?.plain(): String? = (this as BigDecimal?)?.toPlainString()

    private fun stateLines(db: TestDbScope): List<String> {
        val allocations =
            db.sql.rows("SELECT * FROM payment_allocation ORDER BY id").map { row ->
                "payment_allocation|${label("P", (row["id"] as Number).toLong())}|" +
                    "source=${(row["bank_transaction_id"] as Number?)?.toLong()?.let { label("T", it) }}|" +
                    "target=${row["target_kind"]}|amount=${row["amount"].plain()}"
            }
        val invoices =
            db.sql.rows("SELECT * FROM invoice ORDER BY id").map { row ->
                "invoice|${label("I", (row["id"] as Number).toLong())}|open_amount=${row["open_amount"].plain()}"
            }
        val instalments =
            db.sql.rows("SELECT * FROM contract_instalment ORDER BY id").map { row ->
                "contract_instalment|${label("K", (row["id"] as Number).toLong())}|" +
                    "open_amount=${row["open_amount"].plain()}|status=${row["status"]}"
            }
        val entryRows = db.sql.rows("SELECT * FROM bank_statement_transaction ORDER BY id")
        val stamps = entryRows.mapNotNull { it["reversal_processed_at"] }.distinct()
        val entries =
            entryRows.map { row ->
                "bank_statement_transaction|${label("T", (row["id"] as Number).toLong())}|" +
                    "open_amount=${row["open_amount"].plain()}|" +
                    "reversal_processed_at=${if (row["reversal_processed_at"] == null) "null" else "set"}"
            }
        val audits =
            db.sql
                .rows(
                    "SELECT * FROM transaction_audit_log WHERE operation = ?",
                    TransactionAuditDto.TransactionOperation.VOID_RETURNED_DEBIT_ALLOCATION.name,
                ).map { row ->
                    listOf(
                        "audit",
                        "entity=${row["entity_type"]} ${label("P", row["entity_id"].text()!!.toLong())}",
                        "entityName=${relabelTarget(row["entity_name"].text())}",
                        "employee=${row["employee_id"]}/${row["employee_number"]}",
                        "authorization=${row["authorization_type"]}/${row["authorizing_manager_id"]}",
                        "before=${relabelBefore(row["before_state"].text())}",
                        "reason=${relabelReason(row["reason"].text())}",
                    ).joinToString("|")
                }.sorted()
        return allocations + invoices + instalments + entries + listOf("distinct reversal stamps=${stamps.size}") + audits
    }

    private fun targetKindPrefix(kind: String?): String = if (kind == AllocationTargetKind.CONTRACT_INSTALMENT.name) "K" else "I"

    private fun relabelTarget(name: String?): String? {
        val parts = name?.split(" ") ?: return null
        if (parts.size != 2) return name
        return "${parts[0]} ${label(targetKindPrefix(parts[0]), parts[1].toLong())}"
    }

    private fun relabelBefore(state: String?): String? {
        val json = state?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: return state
        val kind = (json["targetKind"] as? JsonPrimitive)?.content
        val relabelled =
            json.mapValues { (key, value) ->
                val text = (value as? JsonPrimitive)?.content
                when {
                    key == "bankTransactionId" && text != null -> JsonPrimitive(label("T", text.toLong()))
                    key == "targetId" && !text.isNullOrEmpty() -> JsonPrimitive(label(targetKindPrefix(kind), text.toLong()))
                    else -> value
                }
            }
        return JsonObject(relabelled.toSortedMap()).toString()
    }

    private fun relabelReason(reason: String?): String? = reason?.replace(Regex("\\d+")) { label("T", it.value.toLong()) }
}
