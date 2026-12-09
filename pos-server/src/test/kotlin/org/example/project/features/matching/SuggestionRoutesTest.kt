package org.example.project.features.matching

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.allocation.SuggestionDto
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.DbBankTransaction
import org.example.project.testutils.seed.accounting.DbInvoice
import org.example.project.testutils.seed.accounting.fx
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HTTP contract for the suggestions endpoint.
 *
 * The behaviour worth guarding hardest is the boring one: **nothing to suggest is 200 with an empty
 * list**, for an ineligible transaction as much as for an unmatched one. A 404 or a 409 there would
 * make the client show a failure for the commonest case in the system.
 */
@Tag("testdb")
@DisplayName("Suggestion Routes")
class SuggestionRoutesTest {
    private lateinit var db: TestDbScope

    private fun bind(scope: TestDbScope) {
        db = scope
    }

    private val ownIban = "DE89370400440532013000"

    private fun setup(scope: TestDbScope) {
        db = scope
        scope.seed.shop()
        scope.seed.manager()
        scope.seed.cashier()
    }

    private fun newTransaction(
        amount: BigDecimal,
        remittance: String? = null,
        reversal: Boolean = false,
        resolved: Boolean = true,
    ): DbBankTransaction {
        val account =
            db.fx.bankAccounts
                .find("iban" to ownIban)
                .firstOrNull()
                ?: db.fx.bankAccounts.insert {
                    this.shopId = db.fx.firstShopId()
                    this.iban = ownIban
                    bankName = "Sparkasse"
                    createdAt = currentTimeStamp()
                }
        val statement =
            db.fx.statements.insert {
                accountIban = ownIban
                if (resolved) this.bankAccountId = account.id
                createdAt = currentTimeStamp()
            }
        return db.fx.transactions.insert {
            this.statementId = statement.id
            bookingDate = currentTimeStamp()
            valueDate = currentTimeStamp()
            this.amount = amount
            creditDebit = "DEBIT"
            remittanceStructuredRef = remittance
            reversalIndicator = reversal
        }
    }

    private fun newInvoice(
        gross: BigDecimal,
        number: String,
    ): DbInvoice =
        db.fx.invoices.insert {
            invoiceNumber = number
            taxInclusiveTotal = gross
            openAmount = gross
            // Dated today: no test here sets a Buchungsbeginn, and reading one creates the
            // default — the first of the current month — which an older invoice would fall before.
            issueDate = currentTimeStamp()
            dueDate = currentTimeStamp()
            createdAt = currentTimeStamp()
        }

    @Test
    fun `without a token it is 401`() {
        testDbApp(setupData = { setup(it) }) { client, _ ->
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/allocations/suggestions?transactionId=1").status,
            )
        }
    }

    @Test
    fun `as a cashier it is 403`() {
        testDbApp(setupData = { setup(it) }) { client, _ ->
            val token = TestAuthHelper.loginAsCashier(client)
            assertEquals(
                HttpStatusCode.Forbidden,
                client.get("/api/allocations/suggestions?transactionId=1") { bearerAuth(token) }.status,
            )
        }
    }

    @Test
    fun `a missing transactionId is 400`() {
        testDbApp(setupData = { setup(it) }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            assertEquals(
                HttpStatusCode.BadRequest,
                client.get("/api/allocations/suggestions") { bearerAuth(token) }.status,
            )
        }
    }

    @Test
    fun `a non-numeric transactionId is 400`() {
        testDbApp(setupData = { setup(it) }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            assertEquals(
                HttpStatusCode.BadRequest,
                client.get("/api/allocations/suggestions?transactionId=abc") { bearerAuth(token) }.status,
            )
        }
    }

    @Test
    fun `an unknown transaction is 404`() {
        testDbApp(setupData = { setup(it) }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/allocations/suggestions?transactionId=999999") { bearerAuth(token) }.status,
            )
        }
    }

    @Test
    fun `a structured reference suggests that invoice exactly`() {
        testDbApp(setupData = { setup(it) }) { client, _ ->
            val id =
                db.seed.write {
                    val invoice = newInvoice(BigDecimal("120.0000"), "RE-2026-0001")
                    newTransaction(BigDecimal("120.0000"), remittance = "RE-2026-0001").id to invoice.id
                }

            val token = TestAuthHelper.loginAsManager(client)
            val response = client.get("/api/allocations/suggestions?transactionId=${id.first}") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status)

            val body: SuggestionDto.ResponseDto = testJson.decodeFromString(response.bodyAsText())
            assertEquals(1, body.total)
            val item = body.items.single()
            assertEquals("INVOICE", item.targetKind)
            assertEquals(listOf(id.second), item.invoiceIds)
            assertEquals("STRUCTURED_REFERENCE", item.signal)
            assertEquals("EXACT", item.strength)
            assertEquals("120.0000", item.amount)
            assertEquals("EUR", item.currency)
            assertEquals("RE-2026-0001", item.label)
        }
    }

    @Test
    fun `a reversal is 200 with an empty list`() {
        testDbApp(setupData = { setup(it) }) { client, _ ->
            val id =
                db.seed.write {
                    newInvoice(BigDecimal("120.0000"), "RE-2026-0001")
                    newTransaction(BigDecimal("120.0000"), remittance = "RE-2026-0001", reversal = true).id
                }

            val token = TestAuthHelper.loginAsManager(client)
            val response = client.get("/api/allocations/suggestions?transactionId=$id") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            val body: SuggestionDto.ResponseDto = testJson.decodeFromString(response.bodyAsText())
            assertEquals(0, body.total)
            assertTrue(body.items.isEmpty())
        }
    }

    @Test
    fun `a statement with no bank account is 200 with an empty list`() {
        testDbApp(setupData = { setup(it) }) { client, _ ->
            val id =
                db.seed.write {
                    newInvoice(BigDecimal("120.0000"), "RE-2026-0001")
                    newTransaction(BigDecimal("120.0000"), remittance = "RE-2026-0001", resolved = false).id
                }

            val token = TestAuthHelper.loginAsManager(client)
            val response = client.get("/api/allocations/suggestions?transactionId=$id") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(testJson.decodeFromString<SuggestionDto.ResponseDto>(response.bodyAsText()).items.isEmpty())
        }
    }

    @Test
    fun `a payment matching nothing is 200 with an empty list`() {
        testDbApp(setupData = { setup(it) }) { client, _ ->
            val id = db.seed.write { newTransaction(BigDecimal("77.7700")).id }

            val token = TestAuthHelper.loginAsManager(client)
            val response = client.get("/api/allocations/suggestions?transactionId=$id") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(testJson.decodeFromString<SuggestionDto.ResponseDto>(response.bodyAsText()).items.isEmpty())
        }
    }
}
