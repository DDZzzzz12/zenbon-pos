package org.example.project.features.zBon

import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.core.error.PosErrorCode
import org.example.project.core.utils.ClosingTopUpRule
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.money.Decimal
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.execSql
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.headerIds
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.closing.linesOf
import org.example.project.testutils.seed.currentBalance
import org.example.project.testutils.seed.dsfinvkEntries
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.fiscal.count
import org.example.project.testutils.seed.fiscal.transactionAuditRows
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.cashBookById
import org.example.project.testutils.seed.zbon.zBons
import org.example.project.testutils.testJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * F59 in the Z-Bon: the Kassenminus guard on tip payouts, the top-up from another cash book (option A)
 * and the bank/payroll settlement (option C).
 *
 * The day: ONE bill, 20.00 + 5.00 employee tip, paid entirely by card. The drawer took nothing in cash
 * (aggregate netCashAmount = 20 − 25 + 5 = 0), yet anna holds 5.00 of employee tips — the drawer would
 * have to advance them. Where a test gives the Ladenkasse a float it is 2.00, so a 5.00 cash payout is
 * short by exactly 3.00.
 */
@DisplayName("Z-Bon tip payouts: Kassenminus, top-up, bank/payroll (F59)")
@Tag("testdb")
class ZBonTipTopUpAndBankPayrollTest {
    private val deviceId = "f59-device"
    private lateinit var db: TestDbScope
    private val fixture by lazy { ClosingTippedDay(db.seed, deviceId, "F59") }
    private val cardDay = listOf(Sale("anna", "5.00", byCard = true))

    private fun anna() = fixture.waiters.getValue("anna").toString()

    private fun cash(amount: String) = ZBonDto.CreateTipPayoutRequestDto(employeeId = anna(), amount = amount)

    private fun bank(amount: String) = ZBonDto.CreateTipPayoutRequestDto(employeeId = anna(), amount = amount, method = TipPayoutMethod.BANK_PAYROLL)

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    // ============================================
    // Kassenminus on the in-closing payout
    // ============================================

    @Test
    fun `a cash payout the drawer cannot cover refuses the closing and writes nothing`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
        }) { client, _ ->
            val response = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(cash("5.00"))))

            assertRefused(response, PosErrorCode.KASSENBUCH_INSUFFICIENT_CASH)
            assertTrue(response.bodyAsText().contains("holds 0.00"), "the refusal names what the drawer holds: ${response.bodyAsText()}")
            assertNoClosing()
        }

    /** Negative control: the same payout with the float that covers it closes. */
    @Test
    fun `negative control - a float that covers the payout lets the closing through`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
            fixture.fund(null, "5.00")
        }) { client, _ ->
            val zBon = closeOk(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(cash("5.00"))))
            assertDecimal("0", zBon.closingBalance, "the float went to anna")
        }

    // ============================================
    // Option A: top-up from another cash book
    // ============================================

    @Test
    fun `the exact shortfall is topped up from the Tresor before the payout, inside the closing`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
            fixture.fund(null, "2.00")
        }) { client, _ ->
            val tresor = fixture.createBook("Tresor")
            fixture.fund(tresor, "10.00")

            val zBon =
                closeOk(
                    client,
                    ZBonDto.CreateZBonRequestDto(
                        tipPayouts = listOf(cash("5.00")),
                        topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "3.00"),
                    ),
                )

            assertDecimal("0", zBon.closingBalance, "2.00 float + 3.00 top-up − 5.00 payout: the exact shortfall leaves the drawer empty")
            run {
                assertDecimal("7.00", balance(tresor), "the Tresor gave 3.00")
                val inLeg = db.headers().single { it.entryType == KassenbuchEntryType.CASH_TRANSFER_IN }
                val outLeg = db.headers().single { it.entryType == KassenbuchEntryType.CASH_TRANSFER_OUT }
                assertEquals(inLeg.transferId, outLeg.transferId, "one Geldtransit, two legs")
                assertTrue(db.seed.cashBookById(inLeg.cashBookId).isFiscal)
                assertEquals(tresor, outLeg.cashBookId)
                assertEquals(zBon.id, inLeg.zBonId, "the Ladenkasse leg is booked IN this closing")
                assertTrue(inLeg.isLocked, "and swept by it")
                assertNotNull(inLeg.linkedDocumentId, "an Eigenbeleg, as for every Geldtransit")
                val aggregate = db.headers().single { it.isZbonAggregate }
                val payout = payoutEntries().single()
                assertTrue(aggregate.id < inLeg.id, "the top-up after the aggregate")
                assertTrue(inLeg.id < payout.id, "and BEFORE the payout it covers")
            }
        }

    /**
     * The Geldtransit rule with a top-up: transfer = min(max(takings + topUp − payouts, 0), drawer).
     * A top-up of 7.00 for a 3.00 shortfall restores the 2.00 float and sends the remaining 2.00
     * straight back to the safe — the drawer never ends above its float.
     */
    @Test
    fun `a top-up above the need restores the float and the rest travels back to the safe`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
            carryFloat("2.00")
        }) { client, _ ->
            val tresor = fixture.routeTakingsToSafe()
            try {
                fixture.fund(tresor, "10.00")
                val zBon =
                    closeOk(
                        client,
                        ZBonDto.CreateZBonRequestDto(
                            tipPayouts = listOf(cash("5.00")),
                            topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "7.00"),
                        ),
                    )

                assertDecimal("2.00", zBon.closingBalance, "the drawer ends at its float")
                run {
                    assertDecimal("5.00", balance(tresor), "10.00 − 7.00 top-up + 2.00 Geldtransit")
                    val dailyTransfer =
                        db.headers().filter { it.entryType == KassenbuchEntryType.CASH_TRANSFER_OUT && db.seed.cashBookById(it.cashBookId).isFiscal }
                    assertEquals(1, dailyTransfer.size)
                    assertDecimal("-2.00", dailyTransfer.single().totalAmount.toPlainString())
                }
            } finally {
                fixture.stopRoutingToSafe()
            }
        }

    /**
     * The dialog's prefill — [ClosingTopUpRule.floatPreservingTopUp], payouts − takings = 5.00 − 0 — is
     * the one top-up that leaves the float untouched: no Geldtransit, the drawer ends at its 2.00 float.
     */
    @Test
    fun `the prefilled float-preserving top-up moves nothing to the safe and keeps the float`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
            carryFloat("2.00")
        }) { client, _ ->
            val tresor = fixture.routeTakingsToSafe()
            try {
                fixture.fund(tresor, "10.00")
                val topUp = ClosingTopUpRule.floatPreservingTopUp(Decimal.parse("5.00"), takings = Decimal.ZERO)
                assertEquals(Decimal.parse("5.00"), topUp)
                val zBon =
                    closeOk(
                        client,
                        ZBonDto.CreateZBonRequestDto(
                            tipPayouts = listOf(cash("5.00")),
                            topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = topUp.toPlainString()),
                        ),
                    )

                assertDecimal("2.00", zBon.closingBalance, "the drawer ends at its float")
                run {
                    assertDecimal("5.00", balance(tresor), "10.00 − 5.00 top-up, nothing sent back")
                    assertTrue(
                        db.headers().none { it.entryType == KassenbuchEntryType.CASH_TRANSFER_OUT && db.seed.cashBookById(it.cashBookId).isFiscal },
                        "no Geldtransit out of the Ladenkasse",
                    )
                }
            } finally {
                fixture.stopRoutingToSafe()
            }
        }

    /** Without a top-up the Geldtransit rule is exactly F58's: nothing moves when the payouts exceed the takings. */
    @Test
    fun `a payout funded by the float moves nothing to the safe`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
            carryFloat("5.00")
        }) { client, _ ->
            fixture.routeTakingsToSafe()
            try {
                val zBon = closeOk(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(cash("5.00"))))
                assertDecimal("0", zBon.closingBalance)
                assertTrue(db.headers().none { it.transferId != null }, "no Geldtransit of nothing")
            } finally {
                fixture.stopRoutingToSafe()
            }
        }

    @Test
    fun `a top-up from a book that does not hold it refuses the closing and writes nothing`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
        }) { client, _ ->
            val tresor = fixture.createBook("Tresor")
            fixture.fund(tresor, "1.00")
            val headersBefore = db.headerIds().size.toLong()

            val response =
                fixture.closeWith(
                    client,
                    ZBonDto.CreateZBonRequestDto(
                        tipPayouts = listOf(cash("5.00")),
                        topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "5.00"),
                    ),
                )

            assertRefused(response, PosErrorCode.KASSENBUCH_INSUFFICIENT_CASH)
            assertTrue(response.bodyAsText().contains("Tresor"), "names the source book: ${response.bodyAsText()}")
            assertNoClosing(headersBefore)
            assertDecimal("1.00", balance(tresor))
        }

    /** Atomicity: the top-up is booked, then the payout guard refuses — the top-up must roll back with the rest. */
    @Test
    fun `a refusal after the top-up was booked leaves no top-up behind`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
            fixture.fund(null, "2.00")
        }) { client, _ ->
            val tresor = fixture.createBook("Tresor")
            fixture.fund(tresor, "10.00")
            val headersBefore = db.headerIds().size.toLong()

            val response =
                fixture.closeWith(
                    client,
                    ZBonDto.CreateZBonRequestDto(
                        tipPayouts = listOf(cash("5.00")),
                        // 2.00 float + 1.00 still leaves 2.00 short
                        topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "1.00"),
                    ),
                )

            assertRefused(response, PosErrorCode.KASSENBUCH_INSUFFICIENT_CASH)
            assertNoClosing(headersBefore)
            run {
                assertTrue(db.headers().none { it.transferId != null }, "no transfer leg survived the rollback")
                assertDecimal("10.00", balance(tresor))
            }
        }

    @Test
    fun `a top-up without cash payouts, or from the Ladenkasse itself, is refused up front`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
        }) { client, _ ->
            val tresor = fixture.createBook("Tresor")
            fixture.fund(tresor, "10.00")
            val fiscalId = db.seed.fiscalBook(db.seed.firstShop().shopId).id

            val withoutPayouts =
                fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(topUp = ZBonDto.ClosingTopUpRequestDto(tresor, "3.00")))
            assertEquals(HttpStatusCode.BadRequest, withoutPayouts.status, withoutPayouts.bodyAsText())

            val bankOnly =
                fixture.closeWith(
                    client,
                    ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(bank("5.00")), topUp = ZBonDto.ClosingTopUpRequestDto(tresor, "3.00")),
                )
            assertEquals(HttpStatusCode.BadRequest, bankOnly.status, "a bank/payroll settlement needs no cash: ${bankOnly.bodyAsText()}")

            val fromLadenkasse =
                fixture.closeWith(
                    client,
                    ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(cash("5.00")), topUp = ZBonDto.ClosingTopUpRequestDto(fiscalId, "5.00")),
                )
            assertEquals(HttpStatusCode.BadRequest, fromLadenkasse.status, fromLadenkasse.bodyAsText())
            assertNoClosing(headersBefore = 1)
        }

    // ============================================
    // Option C: bank / payroll
    // ============================================

    @Test
    fun `a bank-payroll settlement in the closing clears the tip with no cash and no Kassenbuch entry`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
        }) { client, _ ->
            val zBon = closeOk(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(bank("5.00"))))

            val anna = zBon.tipPayouts.single()
            assertDecimal("0", anna.remaining, "the settlement clears the open amount")
            assertDecimal("5.00", anna.paidOut)
            val record = anna.payouts.single()
            assertEquals(TipPayoutMethod.BANK_PAYROLL, record.method)
            assertNull(record.kassenbuchHeaderId)
            assertNull(record.belegNr)
            assertDecimal("0", zBon.closingBalance, "nothing left the drawer")
            run {
                assertEquals(1, db.headerIds().size.toLong(), "only the aggregate — no withdrawal, no Geldtransit")
                val row = db.sql.rows("SELECT method, kassenbuch_header_id FROM employee_tip_payout").single()
                assertEquals(TipPayoutMethod.BANK_PAYROLL.name, row["method"])
                assertNull(row["kassenbuch_header_id"])
                assertEquals(1, auditRows("SETTLE_EMPLOYEE_TIP_BANK_PAYROLL"), "audited like a cash payout")
            }
        }

    @Test
    fun `after the closing - a cash payout the drawer lacks is refused, bank-payroll settles it, and it is reversible once`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
        }) { client, _ ->
            val zBon = fixture.close(client)
            val headersAfterClosing = db.headerIds().size.toLong()
            val dsfinvkBefore = dsfinvkBusinessCases()

            val refused = fixture.payOut(client, zBon.id, anna(), "5.00")
            assertRefused(refused, PosErrorCode.KASSENBUCH_INSUFFICIENT_CASH)
            assertEquals(0, db.count("employee_tip_payout"), "no payout row for a refused payout")

            val settled = fixture.payOut(client, zBon.id, anna(), "5.00", method = TipPayoutMethod.BANK_PAYROLL)
            assertEquals(HttpStatusCode.Created, settled.status, settled.bodyAsText())
            val result = testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), settled.bodyAsText())
            assertEquals(TipPayoutMethod.BANK_PAYROLL, result.method)
            assertNull(result.kassenbuchHeaderId, "no Kassenbuch entry")
            assertDecimal("0", result.status.remaining)
            val payoutId = assertNotNull(result.payoutId)
            run {
                assertEquals(headersAfterClosing, db.headerIds().size.toLong(), "no Kassenbuch entry, so no DSFinV-K or DATEV row either")
            }
            assertEquals(dsfinvkBefore, dsfinvkBusinessCases(), "the DSFinV-K Kassenbuch business cases are untouched")

            val storno = fixture.reverseSettlement(client, zBon.id, payoutId)
            assertEquals(HttpStatusCode.Created, storno.status, storno.bodyAsText())
            val reversed = testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), storno.bodyAsText())
            assertDecimal("5.00", reversed.status.remaining, "open again")
            assertTrue(
                reversed.status.payouts
                    .single()
                    .reversed,
            )

            assertRefused(fixture.reverseSettlement(client, zBon.id, payoutId), PosErrorCode.ZBON_TIP_PAYOUT_ALREADY_REVERSED)
            run {
                assertEquals(headersAfterClosing, db.headerIds().size.toLong(), "the storno books no Kassenbuch entry either")
                assertEquals(2, db.count("employee_tip_payout"), "settlement + its reversal, append-only")
                assertEquals(payoutId, db.sql.longs("SELECT reverses_payout_id FROM employee_tip_payout WHERE reverses_payout_id IS NOT NULL").single())
                assertEquals(1, auditRows("SETTLE_EMPLOYEE_TIP_BANK_PAYROLL"))
                assertEquals(2, auditRows("REVERSE_EMPLOYEE_TIP_SETTLEMENT"), "the storno and the refused second one are both audited")
                assertEquals(1, auditRows("REVERSE_EMPLOYEE_TIP_SETTLEMENT", succeeded = true), "only one storno succeeded")
            }
        }

    @Test
    fun `a cash payout is not reversible through the settlement route, and a covered one is booked`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(cardDay)
            fixture.fund(null, "5.00")
        }) { client, _ ->
            val zBon = fixture.close(client)
            val paid = fixture.payOut(client, zBon.id, anna(), "2.00")
            assertEquals(HttpStatusCode.Created, paid.status, "the drawer holds 5.00: ${paid.bodyAsText()}")
            val result = testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), paid.bodyAsText())
            assertEquals(TipPayoutMethod.CASH, result.method)
            val cashPayoutId = assertNotNull(result.payoutId)

            assertRefused(fixture.reverseSettlement(client, zBon.id, cashPayoutId), PosErrorCode.ZBON_TIP_PAYOUT_NOT_A_PAYOUT)
        }

    // ============================================
    // Helpers
    // ============================================

    private suspend fun closeOk(
        client: HttpClient,
        request: ZBonDto.CreateZBonRequestDto,
    ): ZBonDto.ZBonResponseDto {
        val response = fixture.closeWith(client, request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return testJson.decodeFromString(ZBonDto.ZBonResponseDto.serializer(), response.bodyAsText())
    }

    private suspend fun assertRefused(
        response: HttpResponse,
        code: PosErrorCode,
    ) {
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.Conflict, response.status, body)
        assertEquals(
            code.name,
            Json
                .parseToJsonElement(body)
                .jsonObject["code"]
                ?.jsonPrimitive
                ?.content,
            body,
        )
    }

    /** No closing, no payout row, every bill still open, and no Kassenbuch entry beyond [headersBefore]. */
    private fun assertNoClosing(headersBefore: Long? = null) {
        assertEquals(0, db.count("zbon"), "no closing")
        assertEquals(0, db.count("employee_tip_payout"), "no payout row")
        assertEquals(1, db.sql.long("SELECT count(*) FROM bill WHERE zbon_id IS NULL"), "the bill is still open")
        if (headersBefore != null) {
            assertEquals(headersBefore, db.headerIds().size.toLong(), "no Kassenbuch entry was added")
        } else {
            assertTrue(db.headers().none { it.isZbonAggregate || it.entryType == KassenbuchEntryType.CASH_WITHDRAWAL })
        }
    }

    private fun balance(cashBookId: Long): String = db.seed.currentBalance(db.seed.firstShop().shopId, cashBookId).toPlainString()

    private fun payoutEntries(): List<KassenbuchHeaderRecord> =
        db.headers().filter { !it.isZbonAggregate && db.seed.linesOf(it.id).any { li -> li.kind == KassenbuchLineKind.EMPLOYEE_TIP } }

    /** Audit rows of [operation]; with [succeeded], only those carrying an after-state (a refusal has none). */
    private fun auditRows(
        operation: String,
        succeeded: Boolean = false,
    ): Int = db.transactionAuditRows().count { it.operation == operation && (!succeeded || it.afterState != null) }

    /**
     * A float carried over from a PREVIOUS closing, as a real till has one: [amount] booked into the
     * Ladenkasse, swept (locked) by a prior Z-Bon whose closing balance it is, ended before the day's
     * bills. A float booked inside the period would instead be this period's Bareinlage — which the
     * closing counts as cash takings and moves to the safe (existing rule, `zBonBucket`).
     */
    private fun carryFloat(amount: String) {
        fixture.fund(null, amount)
        val firstBillDay = kotlinx.datetime.LocalDate.parse(db.sql.string("SELECT CAST(min(start_time) AS date) FROM bill")!!)
        val end = kotlinx.datetime.LocalDateTime(firstBillDay, kotlinx.datetime.LocalTime(0, 0))
        val shop = db.seed.firstShop().shopId
        val admin = db.seed.employeeByUsername("admin").id
        val prior = db.fiscalRows.zBonOver(shop, admin, start = end, end = end, nummer = 1L)
        db.fiscalRows.updateZBon(prior, "closing_balance" to BigDecimal(amount))
        // The H2 test locked every header into the prior closing through the entity; one statement here.
        db.execSql("UPDATE kassenbuch_header SET is_locked = TRUE, zbon_id = $prior")
    }

    private fun dsfinvkBusinessCases(): String {
        val service = db.seed.dsfinvkExportService(json = Json { ignoreUnknownKeys = true })
        val entries = db.seed.dsfinvkEntries(db.headerIds())
        val closings = db.seed.zBons()
        return db.seed.read { service.aggregateKassenbuchBusinessCases(entries, closings, "K1").toString() }
    }

    private fun assertDecimal(
        expected: String,
        actual: String,
        message: String? = null,
    ) = assertEquals(0, BigDecimal(expected).compareTo(BigDecimal(actual)), "${message ?: ""} expected $expected, was $actual")
}
