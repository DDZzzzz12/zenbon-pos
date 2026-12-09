package org.example.project.features.kassenbuch

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.number
import org.example.project.features.auth.data.TemporarySessionStore
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.fundFirstShop
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A receipt older than the shop's limit can still be booked — with a reason, and on a manager's
 * authority.
 *
 * The limit (default 31 days) catches typos, but a genuine late receipt — a supplier invoice found
 * weeks later — must remain bookable. GoBD accepts late recording when it is documented, so the
 * override demands a reason, stores it on the entry (`late_booking_reason`), and needs
 * `CASHBOOK_BACKDATE`: a manager books directly; anyone else who may post (e.g. ACCOUNTANT holds
 * `CASHBOOK_WRITE` but not the override) gets a 202 and a manager-approval request. A future date
 * and a date more than a year back stay refused even for a manager.
 */
@DisplayName("Kassenbuch — backdating override past the Beleg-age limit")
@Tag("testdb")
class KassenbuchBackdateOverrideRoutesTest {
    private lateinit var db: TestDbScope

    private val today = currentTimeStamp().date
    private val tooOld = today.minus(DatePeriod(days = 40))

    private fun germanDate(d: LocalDate) = "${d.day.toString().padStart(2, '0')}.${d.month.number.toString().padStart(2, '0')}.${d.year}"

    private class Fixture(
        val tresorId: Long,
        val documentId: Long,
    )

    private fun fixture(uploader: EmployeeRecord): Fixture {
        val shop = db.seed.shop()
        return run {
            val tresor = db.seed.cashBook(shop.shopId, "Tresor", isFiscal = false, datevAccount = "1010")
            val doc =
                ClosingDocuments(db.seed)
                    .create(
                        filename = "late.pdf",
                        fileType = "INVOICE",
                        filePath = "/nonexistent/late.pdf",
                        fileSize = 1024L,
                        uploadedAt = currentTimeStamp(),
                        uploadedBy = uploader.id,
                        contentHash = "hash-late-${uploader.employeeNumber}",
                        mediaType = "application/pdf",
                    ).id
            Fixture(tresor.id, doc)
        }.also {
            // F59: the 12.00 expense is paid out of what the Tresor holds (Kassenminus guard). The
            // deposit is a second Tresor entry, so the assertions below pick the receipt by its
            // belegtext rather than taking "the only Tresor entry".
            db.seed.fundFirstShop("100.00", it.tresorId)
        }
    }

    /** The Tresor entries this test's request books — the receipt, never the funding deposit. */
    private fun bookedReceipts(f: Fixture) = db.headers().filter { it.cashBookId == f.tresorId && it.belegtext == RECEIPT_TEXT }

    private fun body(
        f: Fixture,
        date: LocalDate,
        reason: String?,
    ): String {
        val reasonJson = reason?.let { "\"$it\"" } ?: "null"
        return """{"entryType":"CASH_EXPENSE","lines":[{"vatRate":"19","amount":"12.00"}],""" +
            """"belegDatum":"${germanDate(date)}","belegtext":"$RECEIPT_TEXT","documentId":${f.documentId},""" +
            """"cashBookId":${f.tresorId},"lateBookingReason":$reasonJson}"""
    }

    /** Moves [employee] into the ACCOUNTANT group: may post to the cash book, may not backdate. */
    private fun makeAccountant(employee: EmployeeRecord) =
        check(db.seed.write { db.seed.repository<EmployeeRepository>().setPermissionGroupByCode(employee.id, "ACCOUNTANT") }) { "no employee ${employee.id}" }

    @Test
    fun `a manager books a receipt past the limit with a reason, and the reason is stored`() {
        lateinit var f: Fixture
        testDbApp(setupData = {
            db = it
            f = fixture(db.seed.manager())
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val response =
                client.post("/api/v1/kassenbuch") {
                    bearerAuth(token)
                    setBody(TextContent(body(f, tooOld, "Lieferantenrechnung verspaetet erhalten"), ContentType.Application.Json))
                }

            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            run {
                val header = bookedReceipts(f).single()
                assertEquals(germanDate(tooOld), header.belegDatum, "the receipt keeps its real date")
                assertEquals("Lieferantenrechnung verspaetet erhalten", header.lateBookingReason)
            }
        }
    }

    @Test
    fun `without a reason the receipt past the limit is refused`() {
        lateinit var f: Fixture
        testDbApp(setupData = {
            db = it
            f = fixture(db.seed.manager())
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val response =
                client.post("/api/v1/kassenbuch") {
                    bearerAuth(token)
                    setBody(TextContent(body(f, tooOld, null), ContentType.Application.Json))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }
    }

    @Test
    fun `someone who may post but not backdate gets a manager-approval request`() {
        lateinit var f: Fixture
        testDbApp(
            setupData = {
                db = it
                val bookkeeper = db.seed.manager()
                makeAccountant(bookkeeper)
                f = fixture(bookkeeper)
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "manager", deviceId = "backdate-test-device")
            val pendingBefore = TemporarySessionStore.getPendingRequests().size

            val response =
                client.post("/api/v1/kassenbuch") {
                    bearerAuth(token)
                    setBody(TextContent(body(f, tooOld, "Quittung im Fahrzeug gefunden"), ContentType.Application.Json))
                }

            assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
            val request = TemporarySessionStore.getPendingRequests().last()
            assertEquals(pendingBefore + 1, TemporarySessionStore.getPendingRequests().size)
            assertEquals("BACKDATE_CASH_BOOK_ENTRY", request.operation)
            assertEquals("Quittung im Fahrzeug gefunden", request.details["reason"])
            run {
                assertTrue(
                    bookedReceipts(f).isEmpty(),
                    "nothing is booked until a manager approves",
                )
            }
            TemporarySessionStore.removeRequest(request.requestId)
            TemporarySessionStore.removeDeferredAction(request.requestId)
        }
    }

    @Test
    fun `a receipt more than a year back is refused even for a manager`() {
        lateinit var f: Fixture
        testDbApp(setupData = {
            db = it
            f = fixture(db.seed.manager())
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val response =
                client.post("/api/v1/kassenbuch") {
                    bearerAuth(token)
                    setBody(
                        TextContent(body(f, today.minus(DatePeriod(days = 367)), "Tippfehler im Jahr"), ContentType.Application.Json),
                    )
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }
    }

    @Test
    fun `a reason on a receipt inside the limit is not stored`() {
        lateinit var f: Fixture
        testDbApp(setupData = {
            db = it
            f = fixture(db.seed.manager())
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val response =
                client.post("/api/v1/kassenbuch") {
                    bearerAuth(token)
                    setBody(TextContent(body(f, today, "nicht noetig"), ContentType.Application.Json))
                }

            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            run {
                val header = bookedReceipts(f).single()
                assertNull(header.lateBookingReason, "only an actual override carries a late-booking reason")
            }
        }
    }

    private companion object {
        const val RECEIPT_TEXT = "Spaete Quittung"
    }
}
