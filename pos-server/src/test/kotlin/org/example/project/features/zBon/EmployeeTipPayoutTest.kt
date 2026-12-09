package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.closing.linesOf
import org.example.project.testutils.seed.fiscal.count
import org.example.project.testutils.seed.fiscal.transactionAuditRows
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.cashBookById
import org.example.project.testutils.seed.zbon.headersWhere
import org.example.project.testutils.seed.zbon.tipPayoutsOf
import org.example.project.testutils.testJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `POST /api/z-bon/{id}/tip-payouts` (F51): handing a closing's employee tips (TrinkgeldAN) to the
 * employee in cash after the closing, as a signed Kassenbuch withdrawal.
 *
 * Every guard is exercised through the real route, so the capability rule, the service guard and
 * the in-transaction re-check are all on the path. Each refusal also asserts that NOTHING was booked
 * — a refused payout that still wrote a withdrawal is the failure that matters.
 */
@DisplayName("Employee-tip payout after the Z-Bon (F51)")
@Tag("testdb")
class EmployeeTipPayoutTest {
    private val deviceId = "tip-payout-device"
    private lateinit var db: TestDbScope
    private val fixture by lazy { ClosingTippedDay(db.seed, deviceId, "ETP") }

    /** anna: 3.00 cash + 2.00 card = 5.00 tips; bert: 4.00 cash. */
    private val day =
        listOf(
            Sale("anna", "3.00"),
            Sale("anna", "2.00", byCard = true),
            Sale("bert", "4.00"),
        )

    private fun anna() = fixture.waiters.getValue("anna").toString()

    private fun bert() = fixture.waiters.getValue("bert").toString()

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `the created closing lists each employee's tips, cash and card, as open`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)

            val positions = zBon.tipPayouts.associateBy { it.employeeId }
            assertEquals(setOf(anna(), bert()), positions.keys, "one position per employee with tips")
            assertDecimal("5.00", positions.getValue(anna()).tipTotal, "anna's cash AND card tips")
            assertDecimal("0", positions.getValue(anna()).paidOut)
            assertDecimal("5.00", positions.getValue(anna()).remaining)
            assertDecimal("4.00", positions.getValue(bert()).remaining)
        }

    @Test
    fun `a full payout books a signed fiscal withdrawal of kind EMPLOYEE_TIP and lowers the book balance`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            val balanceBefore = BigDecimal(kassenbuch().getCurrentBalance(null))

            val response = fixture.payOut(client, zBon.id, anna(), "5.00")
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val result = testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), response.bodyAsText())
            assertDecimal("0", result.status.remaining, "nothing left after a full payout")
            assertDecimal("5.00", result.status.paidOut)

            val balanceAfter = BigDecimal(kassenbuch().getCurrentBalance(null))
            assertEquals(0, balanceBefore.subtract(BigDecimal("5.00")).compareTo(balanceAfter), "the drawer's book drops by the payout")

            run {
                val header = db.seed.header(result.kassenbuchHeaderId!!)
                assertEquals(KassenbuchEntryType.CASH_WITHDRAWAL, header.entryType)
                assertTrue(db.seed.cashBookById(header.cashBookId).isFiscal, "paid from the fiscal Ladenkasse")
                assertTrue(header.belegtext.startsWith("TA:Trinkgeld-Auszahlung"), header.belegtext)
                assertEquals(result.belegNr, header.belegNr)
                assertTrue(header.linkedDocumentId != null, "an Eigenbeleg is linked, as for every Kassenbuch entry")
                val line = db.seed.linesOf(header.id).single()
                assertEquals(KassenbuchLineKind.EMPLOYEE_TIP, line.kind)
                assertEquals(0, BigDecimal("-5.00").compareTo(line.vorzBetrag), "a withdrawal is cash OUT")
                assertEquals(null, line.ustSatz, "a tip is not a supply and carries no rate")
                assertTrue(!header.isZbonAggregate)

                val link = db.seed.tipPayoutsOf(zBon.id).single()
                assertEquals(1L, db.count("employee_tip_payout"), "the only payout row")
                assertEquals(zBon.id, link.zBonId)
                assertEquals(UUID.fromString(anna()), link.employeeId)
                assertEquals(result.kassenbuchHeaderId, link.kassenbuchHeaderId)
            }

            // The Z-Bon detail reflects it.
            val detail = getDetail(client, zBon.id)
            val anna = detail.tipPayouts.single { it.employeeId == anna() }
            assertDecimal("0", anna.remaining)
            assertDecimal("4.00", detail.tipPayouts.single { it.employeeId == bert() }.remaining, "bert is untouched")
        }

    @Test
    fun `the payout's text names the closing by its Z-Nr, not its surrogate id`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            // Renumbered so the Z-Nr and the id differ: the text must follow the number (fiscal slice 5, lead ruling 1).
            db.seed.rows.update("zbon", mapOf("zbon_nummer" to 42L), mapOf("zbon_id" to zBon.id))
            assertTrue(zBon.id != 42L, "the test needs an id other than the Z-Nr")

            val response = fixture.payOut(client, zBon.id, anna(), "1.00")
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val result = testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), response.bodyAsText())

            run {
                val nachricht = db.seed.header(result.kassenbuchHeaderId!!).nachricht
                assertEquals("Auszahlung Trinkgeld (Arbeitnehmer) an etp_anna aus Z-Bon Nr. 42", nachricht)
            }
        }

    @Test
    fun `partial payouts are allowed up to the total and never beyond`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)

            assertEquals(HttpStatusCode.Created, fixture.payOut(client, zBon.id, anna(), "1.50").status)
            assertEquals(HttpStatusCode.Created, fixture.payOut(client, zBon.id, anna(), "3.50").status)

            val third = fixture.payOut(client, zBon.id, anna(), "0.01")
            assertEquals(HttpStatusCode.Conflict, third.status)
            assertTrue(third.bodyAsText().contains(PosErrorCode.ZBON_TIP_PAYOUT_EXCEEDS_REMAINING.name), third.bodyAsText())
            assertEquals(2, payoutCount(), "the refused third payout booked nothing")
            assertEquals(2, tipPayoutEntries(), "and wrote no Kassenbuch entry")
        }

    @Test
    fun `an over-payout is refused and books nothing`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)

            val response = fixture.payOut(client, zBon.id, bert(), "4.01")
            assertEquals(HttpStatusCode.Conflict, response.status)
            assertTrue(response.bodyAsText().contains(PosErrorCode.ZBON_TIP_PAYOUT_EXCEEDS_REMAINING.name))
            assertEquals(0, payoutCount())
            assertEquals(0, tipPayoutEntries())
        }

    /** Negative control for the over-payout: the exact remainder is accepted, so the guard is `>`, not `>=`. */
    @Test
    fun `negative control - the exact remaining amount is accepted`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            assertEquals(HttpStatusCode.Created, fixture.payOut(client, zBon.id, bert(), "4.00").status)
            assertEquals(1, payoutCount())
        }

    @Test
    fun `an employee without tips in that closing, an unknown employee and an unknown closing are refused`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            val cashierId =
                db.seed
                    .employeeByUsername("cashier")
                    .id
                    .toString()

            val noTips = fixture.payOut(client, zBon.id, cashierId, "1.00")
            assertEquals(HttpStatusCode.Conflict, noTips.status)
            assertTrue(noTips.bodyAsText().contains(PosErrorCode.ZBON_TIP_PAYOUT_NOT_AVAILABLE.name), noTips.bodyAsText())

            assertEquals(HttpStatusCode.NotFound, fixture.payOut(client, zBon.id, UUID.randomUUID().toString(), "1.00").status)
            assertEquals(HttpStatusCode.NotFound, fixture.payOut(client, zBon.id + 999, anna(), "1.00").status)
            assertEquals(0, payoutCount())
            assertEquals(0, tipPayoutEntries())
        }

    @Test
    fun `malformed amounts and ids are a 400`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            listOf("0", "-1.00", "1.234", "abc", "").forEach { amount ->
                assertEquals(HttpStatusCode.BadRequest, fixture.payOut(client, zBon.id, anna(), amount).status, "amount='$amount'")
            }
            assertEquals(HttpStatusCode.BadRequest, fixture.payOut(client, zBon.id, "not-a-uuid", "1.00").status)
            assertEquals(0, payoutCount())
        }

    @Test
    fun `an operator without CASHBOOK_WRITE gets a 403 and books nothing`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            val response = fixture.payOut(client, zBon.id, anna(), "1.00", username = "cashier")
            assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
            assertEquals(0, payoutCount())
        }

    /**
     * A closing created before the EMPLOYEE_TIP kind booked its tips as a STANDARD line on revenue;
     * paying them out would debit an account the tip never reached. Simulated by downgrading the
     * fresh closing's tip line to its pre-F51 shape.
     */
    @Test
    fun `a closing from before employee-tip bookings offers and accepts no payout`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            val aggregate = db.headersWhere("is_zbon_aggregate = TRUE").single()
            val tipLine = db.seed.linesOf(aggregate.id).single { it.kind == KassenbuchLineKind.EMPLOYEE_TIP }
            // No writer re-kinds a stored line; the H2 test assigned the kind on the entity.
            assertEquals(1L, db.seed.rows.update("kassenbuch_line_item", mapOf("kind" to KassenbuchLineKind.STANDARD), mapOf("id" to tipLine.id)))

            assertTrue(getDetail(client, zBon.id).tipPayouts.isEmpty(), "nothing is offered for a pre-F51 closing")
            val response = fixture.payOut(client, zBon.id, anna(), "1.00")
            assertEquals(HttpStatusCode.Conflict, response.status)
            assertTrue(response.bodyAsText().contains(PosErrorCode.ZBON_TIP_PAYOUT_NOT_AVAILABLE.name))
            assertEquals(0, payoutCount())
        }

    @Test
    fun `a tip payout cannot be corrected through the generic correction`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            val payout =
                testJson.decodeFromString(
                    ZBonDto.TipPayoutResponseDto.serializer(),
                    fixture.payOut(client, zBon.id, anna(), "2.00").bodyAsText(),
                )
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val response =
                client.post("/api/v1/kassenbuch/entries/${payout.kassenbuchHeaderId}/correct") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(
                        KassenbuchDto.CorrectEntryRequestDto(
                            reason = "falscher Mitarbeiter",
                            correctedEntry =
                                KassenbuchDto.CreateKassenbuchEntryRequestDto(
                                    entryType = KassenbuchEntryType.CASH_WITHDRAWAL,
                                    lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = "2.00")),
                                    belegtext = "Korrektur",
                                ),
                        ),
                    )
                }
            assertEquals(HttpStatusCode.UnprocessableEntity, response.status, response.bodyAsText())
            assertTrue(response.bodyAsText().contains("tip-payouts/${payout.kassenbuchHeaderId}/reverse"), "points at the storno action")
            assertEquals(1, tipPayoutEntries(), "no reversal was booked")
        }

    @Test
    fun `a client cannot book an EMPLOYEE_TIP line through the ordinary Kassenbuch route`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            fixture.close(client)
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val response =
                client.post("/api/v1/kassenbuch") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(
                        KassenbuchDto.CreateKassenbuchEntryRequestDto(
                            entryType = KassenbuchEntryType.CASH_WITHDRAWAL,
                            lines = listOf(KassenbuchDto.EntryLineDto(kind = KassenbuchLineKind.EMPLOYEE_TIP, amount = "1.00")),
                            belegtext = "Trinkgeld an mich",
                            documentId = 1L,
                        ),
                    )
                }
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals(0, tipPayoutEntries())
        }

    // ============================================
    // Storno of a payout
    // ============================================

    @Test
    fun `a storno books a signed CORRECTION_IN reversal, restores the book and frees the amount`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            val payout = payOutOk(client, zBon.id, anna(), "5.00")
            val balanceAfterPayout = BigDecimal(kassenbuch().getCurrentBalance(null))

            val response = reverse(client, zBon.id, payout.kassenbuchHeaderId!!)
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val result = testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), response.bodyAsText())
            assertDecimal("5.00", result.status.remaining, "the stornoed amount is open again")
            assertDecimal("0", result.status.paidOut)
            assertEquals(listOf(true), result.status.payouts.map { it.reversed }, "the payout shows as reversed")

            assertEquals(
                0,
                balanceAfterPayout.add(BigDecimal("5.00")).compareTo(BigDecimal(kassenbuch().getCurrentBalance(null))),
                "the cash is back in the book",
            )
            run {
                val storno = db.seed.header(result.kassenbuchHeaderId!!)
                assertEquals(KassenbuchEntryType.CORRECTION_IN, storno.entryType)
                assertEquals(CorrectionRole.REVERSAL, storno.correctionRole)
                assertEquals(payout.kassenbuchHeaderId, storno.correctsHeaderId, "references the original payout")
                assertTrue(db.seed.cashBookById(storno.cashBookId).isFiscal)
                assertTrue(storno.linkedDocumentId != null, "an Eigenbeleg is linked")
                val line = db.seed.linesOf(storno.id).single()
                assertEquals(KassenbuchLineKind.EMPLOYEE_TIP, line.kind)
                assertEquals(0, BigDecimal("5.00").compareTo(line.vorzBetrag), "cash back IN")

                assertEquals(
                    0,
                    BigDecimal("-5.00").compareTo(
                        db.seed
                            .linesOf(payout.kassenbuchHeaderId!!)
                            .single()
                            .vorzBetrag,
                    ),
                    "the payout is untouched",
                )
                val reversalHeader = db.sql.longs("SELECT kassenbuch_header_id FROM employee_tip_payout WHERE reverses_payout_id IS NOT NULL").single()
                assertEquals(result.kassenbuchHeaderId, reversalHeader)
            }

            // Pay again, correctly.
            assertEquals(HttpStatusCode.Created, fixture.payOut(client, zBon.id, anna(), "5.00").status)
            assertDecimal("0", getDetail(client, zBon.id).tipPayouts.single { it.employeeId == anna() }.remaining)
        }

    /**
     * F54 #4: both audit rows name the TSE transaction that signed their entry in
     * `fiscal_record_id` — the reference the TSE's own audit rows carry — instead of leaving it empty.
     */
    @Test
    fun `the payout and storno audit rows carry the signing TSE transaction as fiscal_record_id`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            // The harness signs nothing unless the TSE runs in simulation (as BillCreateResponseTseTest).
            ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.SIMULATION, timeAdminPin = "86420"))
            val (payout, storno) =
                try {
                    val payout = payOutOk(client, zBon.id, anna(), "5.00")
                    val reversed = reverse(client, zBon.id, payout.kassenbuchHeaderId!!)
                    assertEquals(HttpStatusCode.Created, reversed.status, reversed.bodyAsText())
                    payout to testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), reversed.bodyAsText())
                } finally {
                    ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420"))
                }

            val audit = db.transactionAuditRows()
            listOf(
                "PAY_OUT_EMPLOYEE_TIP" to payout.kassenbuchHeaderId,
                "REVERSE_EMPLOYEE_TIP_PAYOUT" to storno.kassenbuchHeaderId,
            ).forEach { (operation, headerId) ->
                val signedBy = db.seed.header(headerId!!).tseTransactionId
                assertNotNull(signedBy, "$operation: the entry is TSE-signed")
                val row = audit.single { it.operation == operation }
                assertEquals(headerId.toString(), row.entityId, operation)
                assertEquals(signedBy.toString(), row.fiscalRecordId, operation)
            }
        }

    @Test
    fun `a payout can be stornoed only once`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            val payout = payOutOk(client, zBon.id, anna(), "2.00")
            assertEquals(HttpStatusCode.Created, reverse(client, zBon.id, payout.kassenbuchHeaderId!!).status)

            val second = reverse(client, zBon.id, payout.kassenbuchHeaderId!!)
            assertEquals(HttpStatusCode.Conflict, second.status)
            assertTrue(second.bodyAsText().contains(PosErrorCode.ZBON_TIP_PAYOUT_ALREADY_REVERSED.name), second.bodyAsText())
            assertEquals(1, reversalEntries(), "the second storno booked nothing")
            assertDecimal("5.00", getDetail(client, zBon.id).tipPayouts.single { it.employeeId == anna() }.remaining)
        }

    @Test
    fun `only a payout of that closing can be stornoed`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = fixture.close(client)
            val payout = payOutOk(client, zBon.id, anna(), "2.00")
            val storno =
                testJson.decodeFromString(
                    ZBonDto.TipPayoutResponseDto.serializer(),
                    reverse(client, zBon.id, payout.kassenbuchHeaderId!!).bodyAsText(),
                )
            val aggregateId = db.headersWhere("is_zbon_aggregate = TRUE").single().id

            listOf(aggregateId, storno.kassenbuchHeaderId).forEach { headerId ->
                val response = reverse(client, zBon.id, headerId!!)
                assertEquals(HttpStatusCode.Conflict, response.status, "headerId=$headerId")
                assertTrue(response.bodyAsText().contains(PosErrorCode.ZBON_TIP_PAYOUT_NOT_A_PAYOUT.name), response.bodyAsText())
            }
            assertEquals(HttpStatusCode.NotFound, reverse(client, zBon.id + 999, payout.kassenbuchHeaderId!!).status)
            assertEquals(HttpStatusCode.BadRequest, reverse(client, zBon.id, payout.kassenbuchHeaderId!!, reason = " ").status)
            assertEquals(HttpStatusCode.Forbidden, reverse(client, zBon.id, payout.kassenbuchHeaderId!!, username = "cashier").status)
            assertEquals(1, reversalEntries())
        }

    // ============================================
    // Helpers
    // ============================================

    private suspend fun payOutOk(
        client: io.ktor.client.HttpClient,
        zBonId: Long,
        employeeId: String,
        amount: String,
    ): ZBonDto.TipPayoutResponseDto {
        val response = fixture.payOut(client, zBonId, employeeId, amount)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), response.bodyAsText())
    }

    private suspend fun reverse(
        client: io.ktor.client.HttpClient,
        zBonId: Long,
        payoutHeaderId: Long,
        reason: String = "falscher Mitarbeiter",
        username: String = "admin",
    ): io.ktor.client.statement.HttpResponse = fixture.reverse(client, zBonId, payoutHeaderId, reason, username)

    private fun reversalEntries(): Int =
        db.headers().count { it.correctionRole == CorrectionRole.REVERSAL && db.seed.linesOf(it.id).any { li -> li.kind == KassenbuchLineKind.EMPLOYEE_TIP } }

    private fun kassenbuch(): KassenbuchService = GlobalContext.get().get()

    private suspend fun getDetail(
        client: io.ktor.client.HttpClient,
        zBonId: Long,
    ): ZBonDto.ZBonResponseDto {
        val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
        val response = client.get("/api/z-bon/$zBonId") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return testJson.decodeFromString(ZBonDto.ZBonResponseDto.serializer(), response.bodyAsText())
    }

    private fun payoutCount(): Int = db.count("employee_tip_payout").toInt()

    /** Kassenbuch entries carrying an EMPLOYEE_TIP line, excluding the closing's own aggregate. */
    private fun tipPayoutEntries(): Int =
        db.headers().count {
            !it.isZbonAggregate &&
                db.seed.linesOf(it.id).any { li -> li.kind == KassenbuchLineKind.EMPLOYEE_TIP }
        }

    private fun assertDecimal(
        expected: String,
        actual: String,
        message: String? = null,
    ) = assertEquals(0, BigDecimal(expected).compareTo(BigDecimal(actual)), "${message ?: ""} expected $expected, got $actual")
}
