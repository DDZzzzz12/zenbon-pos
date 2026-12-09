package org.example.project.features.zBon

import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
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
import org.example.project.testutils.seed.zbon.zBon
import org.example.project.testutils.testJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * F58: employee tips paid out INSIDE the closing — `POST /api/z-bon` with `tipPayouts`.
 *
 * The day: anna 3.00 cash + 2.00 card = 5.00 tips, bert 4.00 cash. Three 20.00 bills, so the drawer
 * took 23 + 24 = 47.00 in cash (the card bill tendered 22.00 by card) — the aggregate's netCashAmount.
 * Paying all 9.00 of tips out in the closing leaves 38.00 in the drawer.
 *
 * Every refusal asserts that NOTHING was written — no closing, no Kassenbuch entry, no Eigenbeleg, no
 * link row, and the bills still unclosed — because a refused closing that left a payout behind is the
 * failure that matters.
 */
@DisplayName("Employee-tip payout inside the Z-Bon (F58)")
@Tag("testdb")
class ZBonInClosingTipPayoutTest {
    private val deviceId = "tip-closing-device"
    private lateinit var db: TestDbScope
    private val fixture by lazy { ClosingTippedDay(db.seed, deviceId, "TIC") }

    private val day =
        listOf(
            Sale("anna", "3.00"),
            Sale("anna", "2.00", byCard = true),
            Sale("bert", "4.00"),
        )

    private fun anna() = fixture.waiters.getValue("anna").toString()

    private fun bert() = fixture.waiters.getValue("bert").toString()

    private fun payout(
        employeeId: String,
        amount: String,
    ) = ZBonDto.CreateTipPayoutRequestDto(employeeId = employeeId, amount = amount)

    private fun everything() = listOf(payout(anna(), "5.00"), payout(bert(), "4.00"))

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    // ============================================
    // The dialog's preview
    // ============================================

    @Test
    fun `the open-period preview lists each employee's tips, split cash and card`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val response = fixture.openPeriodTips(client)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val tips =
                testJson
                    .decodeFromString(
                        kotlinx.serialization.builtins.ListSerializer(ZBonDto.OpenPeriodTipDto.serializer()),
                        response.bodyAsText(),
                    ).associateBy { it.employeeId }

            assertEquals(setOf(anna(), bert()), tips.keys, "one row per employee with employee tips")
            assertDecimal("5.00", tips.getValue(anna()).tipTotal)
            assertDecimal("3.00", tips.getValue(anna()).cashTip)
            assertDecimal("2.00", tips.getValue(anna()).cardTip, "the card-paid bill's tip is the card part")
            assertDecimal("4.00", tips.getValue(bert()).cashTip)
            assertDecimal("0", tips.getValue(bert()).cardTip)

            // The preview IS what the closing then stores per employee.
            val zBon = fixture.close(client)
            zBon.tipPayouts.forEach { assertDecimal(tips.getValue(it.employeeId).tipTotal, it.tipTotal, it.employeeName) }
        }

    // ============================================
    // Payouts + closing in one call
    // ============================================

    @Test
    fun `payouts in the closing are booked, signed and swept into that same closing`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.SIMULATION, timeAdminPin = "86420"))
            val zBon =
                try {
                    closeOk(client, ZBonDto.CreateZBonRequestDto(tipPayouts = everything()))
                } finally {
                    ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420"))
                }

            // The closing's own answer already shows everything paid.
            zBon.tipPayouts.forEach {
                assertDecimal("0", it.remaining, "${it.employeeName}: nothing left after the in-closing payout")
                assertDecimal(it.tipTotal, it.paidOut)
            }

            run {
                val aggregate = db.headers().single { it.isZbonAggregate }
                assertDecimal("47.00", aggregate.totalAmount.toPlainString(), "the aggregate still books the day's takings, tips included")
                assertDecimal(
                    "9.00",
                    db.seed
                        .linesOf(aggregate.id)
                        .single { it.kind == KassenbuchLineKind.EMPLOYEE_TIP }
                        .vorzBetrag
                        .toPlainString(),
                )

                val payouts = payoutEntries()
                assertEquals(2, payouts.size)
                payouts.forEach { header ->
                    assertEquals(KassenbuchEntryType.CASH_WITHDRAWAL, header.entryType)
                    assertEquals(zBon.id, header.zBonId, "${header.belegNr}: booked IN this closing")
                    assertTrue(header.isLocked, "${header.belegNr}: swept by this closing")
                    assertTrue(db.seed.cashBookById(header.cashBookId).isFiscal)
                    assertNotNull(header.linkedDocumentId, "${header.belegNr}: an Eigenbeleg, as for every payout")
                    assertNotNull(header.tseTransactionId, "${header.belegNr}: TSE-signed in phase 2")
                    assertTrue(header.belegNr > aggregate.belegNr, "booked after the aggregate whose line credits the tips")
                    assertTrue(header.belegtext.startsWith("TA:Trinkgeld-Auszahlung"), header.belegtext)
                }
                val links = db.sql.rows("SELECT zbon_id, kassenbuch_header_id FROM employee_tip_payout ORDER BY id")
                assertEquals(setOf(zBon.id), links.map { it["zbon_id"] as Long }.toSet(), "linked to the closing whose tips they pay")
                assertEquals(payouts.map { it.id }.toSet(), links.map { it["kassenbuch_header_id"] as Long? }.toSet())

                val closing = db.seed.zBon(zBon.id)
                assertDecimal("47.00", closing.cashRevenue.toPlainString(), "takings are unchanged by the payout")
                assertDecimal("-9.00", closing.expenses.toPlainString(), "the payouts leave the drawer in this closing")
                assertDecimal("38.00", closing.closingBalance.toPlainString(), "expected cash at closing excludes the paid-out tips")

                val audit = db.transactionAuditRows().filter { it.operation == "PAY_OUT_EMPLOYEE_TIP" }
                listOf(payouts[0], payouts[1]).forEach { header ->
                    val row = audit.single { it.entityId == header.id.toString() }
                    assertEquals(header.tseTransactionId!!.toString(), row.fiscalRecordId)
                }
            }
            assertDecimal("38.00", kassenbuch().getCurrentBalance(null), "the book balance carries the payouts")
        }

    @Test
    fun `the drawer count is compared against the drawer after the payouts`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            closeOk(client, ZBonDto.CreateZBonRequestDto(countedAmount = "38.00", tipPayouts = everything()))
            assertEquals(0, differenceEntries(), "38.00 counted after paying out 9.00 of tips is an exact drawer")
        }

    /** Negative control for the count: without the payouts, the same 38.00 is a 9.00 shortage. */
    @Test
    fun `negative control - the same count without payouts books a shortage of the tips`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            closeOk(client, ZBonDto.CreateZBonRequestDto(countedAmount = "38.00"))
            val difference = db.headers().single { it.entryType == KassenbuchEntryType.CASH_SHORTAGE }
            assertDecimal("-9.00", difference.totalAmount.toPlainString())
        }

    // ============================================
    // Refusals — nothing written
    // ============================================

    @Test
    fun `an over-limit payout refuses the closing and books nothing, not even the count`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val documents = documentCount()
            val response =
                fixture.closeWith(
                    client,
                    ZBonDto.CreateZBonRequestDto(countedAmount = "10.00", tipPayouts = listOf(payout(anna(), "5.01"), payout(bert(), "4.00"))),
                )
            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            assertTrue(response.bodyAsText().contains(PosErrorCode.ZBON_TIP_PAYOUT_EXCEEDS_REMAINING.name), response.bodyAsText())
            assertNothingWritten(documents)

            // Negative control: the exact amount goes through, so the guard is `>`, not `>=`.
            closeOk(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(payout(anna(), "5.00"))))
            assertEquals(1, payoutRows())
        }

    @Test
    fun `an open table refuses the closing before any payout is booked`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
            fixture.leaveTableOpen()
        }) { client, _ ->
            val documents = documentCount()
            val response = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(countedAmount = "38.00", tipPayouts = everything()))
            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            assertTrue(response.bodyAsText().contains(PosErrorCode.ZBON_TABLES_OPEN.name), response.bodyAsText())
            assertNothingWritten(documents)
        }

    @Test
    fun `an operator without CASHBOOK_WRITE gets a 403 for payouts and nothing is written`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
            moveToGroup(
                it,
                "cashier",
                ZBON_CLOSER_ONLY,
                setOf(Capability.SELF_READ, Capability.ZBON_READ, Capability.ZBON_CLOSE),
            )
        }) { client, _ ->
            val documents = documentCount()
            val response = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(tipPayouts = everything()), username = "cashier")
            assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
            assertNothingWritten(documents)

            val preview = fixture.openPeriodTips(client, username = "cashier")
            assertEquals(HttpStatusCode.Forbidden, preview.status, "the preview needs at least the cash book's read capability")

            // Positive control: the same operator may close the day — it is the payouts that need the
            // cash-book capability, so the 403 above came from the service guard, not the route.
            val closed = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(), username = "cashier")
            assertEquals(HttpStatusCode.Created, closed.status, closed.bodyAsText())
            assertEquals(0, payoutRows())
        }

    @Test
    fun `a cash-book reader may see the open-period tips but not pay them out`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
            moveToGroup(
                it,
                "cashier",
                CASHBOOK_READER,
                setOf(Capability.SELF_READ, Capability.ZBON_READ, Capability.ZBON_CLOSE, Capability.CASHBOOK_READ),
            )
        }) { client, _ ->
            // The preview books nothing, so it is a read: CASHBOOK_READ, like the dialog's other lookups.
            val preview = fixture.openPeriodTips(client, username = "cashier")
            assertEquals(HttpStatusCode.OK, preview.status, preview.bodyAsText())

            // Paying out is still the cash book's write capability, refused before anything is booked.
            val documents = documentCount()
            val response = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(tipPayouts = everything()), username = "cashier")
            assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
            assertNothingWritten(documents)
        }

    @Test
    fun `an employee without tips, a repeated employee and a malformed amount are refused`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val cashier =
                db.seed
                    .employeeByUsername("cashier")
                    .id
                    .toString()
            val documents = documentCount()

            val noTips = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(payout(cashier, "1.00"))))
            assertEquals(HttpStatusCode.Conflict, noTips.status, noTips.bodyAsText())
            assertTrue(noTips.bodyAsText().contains(PosErrorCode.ZBON_TIP_PAYOUT_NOT_AVAILABLE.name), noTips.bodyAsText())

            val twice = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(payout(anna(), "1.00"), payout(anna(), "1.00"))))
            assertEquals(HttpStatusCode.BadRequest, twice.status, "one row per employee: a repeat could split the limit")

            listOf("0", "-1.00", "1.234", "abc").forEach { amount ->
                val response = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(payout(anna(), amount))))
                assertEquals(HttpStatusCode.BadRequest, response.status, "amount='$amount'")
            }
            val badId = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(payout("not-a-uuid", "1.00"))))
            assertEquals(HttpStatusCode.BadRequest, badId.status)
            assertNothingWritten(documents)
        }

    // ============================================
    // Unchanged behaviour and the after-closing path
    // ============================================

    @Test
    fun `an empty payout list closes exactly as before`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = closeOk(client, ZBonDto.CreateZBonRequestDto(tipPayouts = emptyList()))
            assertEquals(0, payoutRows())
            assertEquals(0, payoutEntries().size)
            assertDecimal("5.00", zBon.tipPayouts.single { it.employeeId == anna() }.remaining, "everything stays open")
            assertDecimal(
                "47.00",
                db.seed
                    .zBon(zBon.id)
                    .closingBalance
                    .toPlainString(),
            )
        }

    @Test
    fun `the remainder is paid after the closing, into the next period, up to the tip and no further`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = closeOk(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(payout(anna(), "2.00"))))
            assertDecimal("3.00", zBon.tipPayouts.single { it.employeeId == anna() }.remaining, "the reduced row leaves 3.00 open")

            val later = fixture.payOut(client, zBon.id, anna(), "3.00")
            assertEquals(HttpStatusCode.Created, later.status, later.bodyAsText())
            val result = testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), later.bodyAsText())
            assertDecimal("0", result.status.remaining)
            assertDecimal("5.00", result.status.paidOut, "in-closing and after-closing payouts count against the same tips")
            assertEquals(2, result.status.payouts.size)

            val header = db.seed.header(result.kassenbuchHeaderId!!)
            assertNull(header.zBonId, "a payout after the closing is open business of the NEXT period")
            assertTrue(!header.isLocked)

            val tooMuch = fixture.payOut(client, zBon.id, anna(), "0.01")
            assertEquals(HttpStatusCode.Conflict, tooMuch.status, "nothing is left to pay")
        }

    @Test
    fun `an in-closing payout can be stornoed after the closing, freeing its amount`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val zBon = closeOk(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(payout(bert(), "4.00"))))
            val record =
                zBon.tipPayouts
                    .single { it.employeeId == bert() }
                    .payouts
                    .single()

            val storno = fixture.reverse(client, zBon.id, record.kassenbuchHeaderId!!)
            assertEquals(HttpStatusCode.Created, storno.status, storno.bodyAsText())
            val result = testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), storno.bodyAsText())
            assertDecimal("4.00", result.status.remaining, "open = tips - payouts + reversals")
        }

    /** One payload definition for both paths: the same amount signs the identical processData. */
    @Test
    fun `an in-closing payout signs the same payload as a payout after the closing`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.SIMULATION, timeAdminPin = "86420"))
            try {
                val zBon = closeOk(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(payout(anna(), "2.00"))))
                assertEquals(HttpStatusCode.Created, fixture.payOut(client, zBon.id, anna(), "2.00").status)
            } finally {
                ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420"))
            }
            val (inClosing, after) =
                payoutEntries().sortedBy { it.id }.map {
                    val tseId = assertNotNull(it.tseTransactionId)
                    db.sql.rows("SELECT process_type, process_data_hash FROM tse_transaction WHERE id = ?", tseId).single()
                }
            assertEquals(inClosing["process_type"], after["process_type"])
            assertNotNull(inClosing["process_data_hash"])
            assertEquals(inClosing["process_data_hash"], after["process_data_hash"], "byte-identical signed processData")
        }

    // ============================================
    // Helpers
    // ============================================

    private suspend fun closeOk(
        client: HttpClient,
        request: ZBonDto.CreateZBonRequestDto,
    ): ZBonDto.ZBonResponseDto {
        val response: HttpResponse = fixture.closeWith(client, request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return testJson.decodeFromString(ZBonDto.ZBonResponseDto.serializer(), response.bodyAsText())
    }

    private fun documentCount(): Long = db.count("documents")

    private fun assertNothingWritten(documentsBefore: Long) {
        assertEquals(0, db.count("zbon"), "no closing")
        assertEquals(0, db.count("kassenbuch_header"), "no Kassenbuch entry — payout, count difference or aggregate")
        assertEquals(0, db.count("employee_tip_payout"), "no payout link row")
        assertEquals(documentsBefore, db.count("documents"), "no Eigenbeleg")
        assertEquals(3, db.sql.long("SELECT count(*) FROM bill WHERE zbon_id IS NULL"), "every bill still open")
    }

    /** Kassenbuch entries carrying an EMPLOYEE_TIP line, excluding the closing's own aggregate. */
    private fun payoutEntries(): List<KassenbuchHeaderRecord> =
        db
            .headers()
            .filter { !it.isZbonAggregate && db.seed.linesOf(it.id).any { li -> li.kind == KassenbuchLineKind.EMPLOYEE_TIP } }
            .sortedBy { it.belegNr }

    private fun differenceEntries(): Int =
        db.headers().count {
            it.entryType == KassenbuchEntryType.CASH_SURPLUS || it.entryType == KassenbuchEntryType.CASH_SHORTAGE
        }

    private fun payoutRows(): Int = db.count("employee_tip_payout").toInt()

    private fun kassenbuch(): KassenbuchService = GlobalContext.get().get()

    /**
     * Re-homes [username] into a fresh group holding exactly [capabilities], through the permission-group and employee
     * repositories (the H2 test inserted the group, its capability rows and the assignment with table objects).
     */
    private fun moveToGroup(
        scope: TestDbScope,
        username: String,
        code: String,
        capabilities: Set<Capability>,
    ) {
        val seed = scope.seed
        val employee = seed.employeeByUsername(username).id
        seed.write {
            check(seed.repository<PermissionGroupRepository>().createGroup(code, code, "test group", capabilities)) { "group $code exists" }
            check(seed.repository<EmployeeRepository>().setPermissionGroupByCode(employee, code)) { "no employee $username" }
        }
    }

    private fun assertDecimal(
        expected: String,
        actual: String,
        message: String? = null,
    ) = assertEquals(0, BigDecimal(expected).compareTo(BigDecimal(actual)), "${message ?: ""} expected $expected, got $actual")

    private companion object {
        const val ZBON_CLOSER_ONLY = "ZBON_CLOSER_ONLY"
        const val CASHBOOK_READER = "CASHBOOK_READER"
    }
}
