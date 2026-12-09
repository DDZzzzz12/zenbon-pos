package org.example.project.features.bill

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.bill.BillKind
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.db.DatabaseEngine
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.data.service.BillServiceImpl
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.mapper.BillRelationLoader
import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.features.salesinvoice.data.service.SalesInvoiceServiceImpl
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.features.tse.data.service.TseSaleSigningGateway
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.boolOrNull
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.openSession
import org.example.project.testutils.seed.sales.SeededRebookFixture
import org.example.project.testutils.seed.sales.SeededRebookFixture.Sale
import org.example.project.testutils.seed.sales.SeededRebookFixture.SaleSpec
import org.example.project.testutils.seed.sales.SeededRebookFixture.Tender
import org.example.project.testutils.seed.sales.billInvoiceLink
import org.example.project.testutils.seed.sales.billRepositories
import org.example.project.testutils.seed.sales.billResponse
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.promotion
import org.example.project.testutils.seed.sales.updateProduct
import org.example.project.testutils.seed.sales.updatePromotion
import org.example.project.testutils.seed.sales.zBon
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.uuid
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Zahlartwechsel as Storno + Neubuchung (spec 2026-09-29 §1): `rebookBill` stornos the bill and books
 * the same items again as a new bill — under the original seller, with the requested tender and the
 * new bill's whole tip — in ONE transaction, then signs the Storno and the Neubuchung.
 *
 * Every bill goes through the REAL service. Under TseMode.SIMULATION `TseTransaction.processDataHash`
 * stores the signed processData verbatim, so it witnesses the exact bytes handed to the TSE.
 */
@Tag("testdb")
@DisplayName("Zahlartwechsel — Storno + Neubuchung")
class BillRebookTest {
    private val deviceId = "zw-rebook-device"
    private val fixtureDeviceId = deviceId
    private lateinit var db: TestDbScope
    private lateinit var fixture: SeededRebookFixture

    @AfterEach
    fun tearDown() {
        NotificationHub.resetForTest()
        BillNumberTracker.clearAll()
    }

    // ------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------

    private fun request(
        vararg payments: Pair<String, Long>,
        tips: String = "0.00",
        voucherRedeem: List<VoucherDto.RedeemVoucherRequestDto> = emptyList(),
    ) = BillDto.RebookRequestDto(
        payments = payments.map { (amount, typeId) -> PaymentDto.PaymentRequest(amount = amount, paymentTypeId = typeId) },
        voucherRedeem = voucherRedeem,
        tips = tips,
    )

    /** Bill [id]'s row, column name → value. */
    private fun bill(id: Long): Map<String, Any?> = db.sql.rows("SELECT * FROM bill WHERE id = ?", id).single()

    private fun stornoOf(billId: Long): Map<String, Any?> = db.sql.rows("SELECT * FROM bill WHERE deleted_bill_id = ?", billId).single()

    private val Map<String, Any?>.id: Long get() = this.long("id")

    private fun Map<String, Any?>.money(column: String): BigDecimal = this.decimal(column)

    /** The processData the TSE signed for [bill] — SIMULATION stores it verbatim in processDataHash. */
    private fun signedProcessData(bill: Map<String, Any?>): String {
        val tse = assertNotNull(bill.longOrNull("tse_transaction_id"), "bill ${bill["bill_number"]} must be TSE-signed, or this proves nothing")
        return db.sql.string("SELECT process_data_hash FROM tse_transaction WHERE id = ?", tse)!!
    }

    private fun signedProcessData(billId: Long): String = signedProcessData(bill(billId))

    private fun assertMoney(
        expected: String,
        actual: BigDecimal?,
        what: String,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$what: expected $expected, got ${actual?.toPlainString()}")

    private fun assertMoney(
        expected: String,
        actual: String,
        what: String,
    ) = assertMoney(expected, BigDecimal(actual), what)

    private fun billCount(): Long = db.sql.long("SELECT count(*) FROM bill")

    private fun sessionCompleted(sessionId: Long): Boolean =
        db.sql
            .rows("SELECT completed FROM table_session WHERE table_session_id = ?", sessionId)
            .single()
            .bool("completed")

    /** The final prices of session [sessionId]'s OPEN lines, by id. */
    private fun openLines(sessionId: Long): List<BigDecimal> =
        db.sql.rows("SELECT final_price FROM t_order_item WHERE table_session_id = ? AND item_status = 'OPEN' ORDER BY id", sessionId).map {
            it.money("final_price")
        }

    /** The voucher redemption of bill [billId]'s one payment. */
    private fun redeemOfPayment(billId: Long): Map<String, Any?> =
        db.sql
            .rows(
                "SELECT r.voucher_number, r.redeem_amount, r.reversed_by_bill_id FROM voucher_redeem r JOIN payment p ON p.id = r.payment_id WHERE p.bill_id = ?",
                billId,
            ).single()

    /** Bill [billId]'s one payment: (payment type, creates receivable). */
    private fun onlyPayment(billId: Long): Pair<Long, Boolean> =
        db.sql.rows("SELECT payment_type_id, creates_receivable FROM payment WHERE bill_id = ?", billId).single().let {
            it.long("payment_type_id") to it.bool("creates_receivable")
        }

    private fun remaining(voucherNumber: String): BigDecimal =
        db.sql
            .rows("SELECT remaining_value FROM voucher WHERE voucher_number = ?", voucherNumber)
            .single()
            .money("remaining_value")

    /** An ACTIVE internal voucher worth [value], issued by a (paid) voucher-sale line of its own. */
    private fun seedVoucher(
        number: String,
        value: String,
    ) {
        val seed = db.seed
        val tws = seed.tableWithSession("VS${number.takeLast(4)}")
        val category = seed.category("VS Cat $number")
        val product = seed.product(category.id, "Gutschein $number", "VS_$number", value)
        val vat = seed.defaultVatRates().first()
        val saleLine = seed.orderLine(tws.sessionId, product.id, vat, value, status = ItemStatus.PAID)
        seed.write { seed.repository<VoucherRepository>().create(NewVoucher(number, saleLine, Decimal.parse(value))) }
    }

    private fun redeem(
        voucherNumber: String,
        amount: String,
    ) = VoucherDto.RedeemVoucherRequestDto(voucherNumber = voucherNumber, redeemedAmount = amount, voucherSource = VoucherSourceType.INTERNAL)

    /** A BILL_WIDE percentage promotion valid from now until [validForSeconds] from now. */
    private fun seedBillWidePromotion(
        percent: String,
        validForSeconds: Long = 60,
    ): Long {
        val author = db.seed.admin(employeeNumber = "PROMO_A", username = "promo_a")
        val now = currentTimeStamp()
        return db.seed.promotion(
            name = "$percent % auf alles",
            discountType = DiscountType.PERCENTAGE,
            discountValue = percent,
            scope = PromotionScope.BILL_WIDE,
            createdBy = author.id,
            validFrom = now,
            validUntil = now.toJavaLocalDateTime().plusSeconds(validForSeconds).toKotlinLocalDateTime(),
        )
    }

    private fun engine(): DatabaseEngine = GlobalContext.get().get()

    private fun invoiceService() =
        SalesInvoiceServiceImpl(
            numbers = ArNumberSequenceRepositoryImpl(engine()),
            billFacts = GlobalContext.get().get(),
            configManager = GlobalContext.get().get(),
            allocationWriter = GlobalContext.get().get(),
            dbErrors = engine().errors,
            writeLock = engine().writeLock,
            invoices = GlobalContext.get().get(),
            debtors = GlobalContext.get().get(),
            shops = GlobalContext.get().get(),
            documents = GlobalContext.get().get(),
            tx = GlobalContext.get().get(),
            archiver = GlobalContext.get().get(),
            auditor = GlobalContext.get().get(),
            terminals = GlobalContext.get().get(),
            employees = GlobalContext.get().get(),
            clearingBills = GlobalContext.get().get(),
        )

    private val buyer = InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    private fun draftInvoiceFor(billId: Long): Long =
        runBlocking {
            invoiceService().createFromBill(billId, buyer, createdBy = null)
        }.id

    private fun invoicesFor(billId: Long): Long = db.sql.long("SELECT count(*) FROM sales_invoice WHERE bill_id = ?", billId)

    /** Closes bill [billId]'s day: a zero Z-Bon (start = end = now) of the first shop by the bill's employee, stamped on the bill. */
    private fun closeBusinessDay(billId: Long) {
        val now = currentTimeStamp()
        val shopId = db.sql.long("SELECT min(shop_id) FROM shop_info")
        val zBon = db.seed.zBon(shopId, bill(billId).uuid("employee_id"), start = now, end = now, nummer = 1L)
        db.seed.rows.update("bill", mapOf("zbon_id" to zBon), mapOf("id" to billId))
    }

    /**
     * Asserts that [rebook] is refused with [code] and that the refusal rolled everything back: no
     * bill row was written, the original still stands, and [vouchers] keep their balances.
     */
    private fun assertRefused(
        code: PosErrorCode,
        sale: Sale,
        vouchers: List<String> = emptyList(),
        rebook: () -> Unit,
    ): PosException {
        val billsBefore = billCount()
        val balancesBefore = vouchers.map(::remaining)
        val reasonBefore = bill(sale.billId)["deleting_reason"]

        val error = assertFailsWith<PosException> { rebook() }

        assertEquals(code, error.code, error.message)
        assertEquals(billsBefore, billCount(), "a refused rebook writes no bill (${error.message})")
        assertEquals(balancesBefore, vouchers.map(::remaining), "a refused rebook leaves voucher balances alone")
        assertEquals(reasonBefore, bill(sale.billId)["deleting_reason"], "the original is untouched")
        return error
    }

    // ------------------------------------------------------------------------------------------
    // 1–3: the Storno and the Neubuchung each sign what they print
    // ------------------------------------------------------------------------------------------

    @Test
    fun `employee tip added on card - storno and new bill sign what they print`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            fixture.withSimulationTse {
                val sale = fixture.closeSale(TipRecipient.EMPLOYEE)

                val rebooked = fixture.rebook(sale, request("25.00" to sale.cardTypeId, tips = "2.00"))

                assertEquals(BillKind.REBOOKING, rebooked.relations.kind)
                assertEquals(sale.billId, rebooked.relations.rebooksBill?.billId)
                assertMoney("2.00", rebooked.tips, "new bill tips")
                assertMoney("25.00", rebooked.paidAmount, "new bill paidAmount")
                assertEquals(TipRecipient.EMPLOYEE.name, rebooked.tipRecipient)
                assertEquals(sale.closerId, rebooked.employeeId, "booked under the original seller")
                assertMoney("23.00", rebooked.vatDetails.sumOf { BigDecimal(it.totalAmount) }, "a TrinkgeldAN tip is no VAT row")

                val stornoed = bill(sale.billId)
                assertNotNull(stornoed["deleting_reason"], "the original is cancelled")
                val storno = stornoOf(sale.billId)
                assertEquals(StornoReason.ZAHLARTWECHSEL.name, storno["storno_reason"])
                assertEquals(
                    StornoReason.ZAHLARTWECHSEL,
                    db.seed
                        .read {
                            db.seed.repository<BillRelationLoader>().load(
                                listOf(storno.id),
                                db.seed.billInvoiceLink(),
                            )
                        }.getValue(storno.id)
                        .stornoReason,
                    "the Storno's relations name it a Zahlartwechsel, so its chip reads as a payment change",
                )
                assertMoney("-23.00", storno.money("paid_amount"), "Storno paidAmount")
                assertEquals("Beleg^-23.00_0.00_0.00_0.00_0.00^-23.00:Unbar", signedProcessData(storno))
                assertEquals("Beleg^23.00_0.00_0.00_0.00_2.00^25.00:Unbar", signedProcessData(rebooked.billId))
            }
        }

    @Test
    fun `owner tip becomes revenue at 19 percent`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            fixture.withSimulationTse {
                val sale = fixture.closeSale(TipRecipient.OWNER)

                val rebooked = fixture.rebook(sale, request("25.00" to sale.cardTypeId, tips = "2.00"))

                assertEquals(TipRecipient.OWNER.name, rebooked.tipRecipient)
                assertMoney("25.00", rebooked.vatDetails.sumOf { BigDecimal(it.totalAmount) }, "an owner tip is turnover")
                val row19 = rebooked.vatDetails.single()
                val expectedVat = BigDecimal("25.00") - BigDecimal("25.00").divide(BigDecimal("1.19"), 2, RoundingMode.HALF_UP)
                assertMoney(expectedVat.toPlainString(), row19.vatAmount, "19 % VAT on 25.00, derived by subtraction")
                assertEquals("Beleg^25.00_0.00_0.00_0.00_0.00^25.00:Unbar", signedProcessData(rebooked.billId))
            }
        }

    @Test
    fun `cash to card without tip`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            fixture.withSimulationTse {
                val sale = fixture.closeSale(TipRecipient.EMPLOYEE, payByCard = false)

                val rebooked = fixture.rebook(sale, request("23.00" to sale.cardTypeId))

                assertEquals("Beleg^-23.00_0.00_0.00_0.00_0.00^-23.00:Bar", signedProcessData(stornoOf(sale.billId)))
                assertEquals("Beleg^23.00_0.00_0.00_0.00_0.00^23.00:Unbar", signedProcessData(rebooked.billId))
            }
        }

    @Test
    fun `the original tip recipient survives a role change of the seller`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            fixture.withSimulationTse {
                val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
                db.seed.rows.update("employees", mapOf("role" to EmployeeRole.ADMIN), mapOf("employee_id" to java.util.UUID.fromString(sale.closerId)))

                val rebooked = fixture.rebook(sale, request("25.00" to sale.cardTypeId, tips = "2.00"))

                assertEquals(TipRecipient.EMPLOYEE.name, rebooked.tipRecipient, "the original's TrinkgeldAN, not the seller's new role")
                assertMoney("23.00", rebooked.vatDetails.sumOf { BigDecimal(it.totalAmount) }, "an employee tip is no VAT row")
                assertEquals("Beleg^23.00_0.00_0.00_0.00_2.00^25.00:Unbar", signedProcessData(rebooked.billId))
            }
        }

    // ------------------------------------------------------------------------------------------
    // 4–6: who, where, and in which mode the Neubuchung is booked
    // ------------------------------------------------------------------------------------------

    @Test
    fun `booked under the original seller even when a manager rebooks`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val manager = db.seed.manager(employeeNumber = "ZW_BOSS", username = "zw_boss")

            val rebooked = fixture.rebook(sale, request("23.00" to sale.cashTypeId), actorId = manager.id.toString())

            assertEquals(sale.closerId, rebooked.employeeId, "the Neubuchung stays the seller's sale")
            assertEquals(sale.closerId, stornoOf(sale.billId)["employee_id"].toString())
            val audit =
                db.sql
                    .rows(
                        "SELECT employee_id, entity_id, entity_name, after_state FROM transaction_audit_log " +
                            "WHERE operation = 'REBOOK_BILL' ORDER BY id DESC LIMIT 1",
                    ).single()
            assertEquals(manager.id.toString(), audit["employee_id"], "the actor is who rebooked")
            assertEquals(sale.billId.toString(), audit["entity_id"], "the row names the rebooked bill")
            val stornoNumber = stornoOf(sale.billId)["bill_number"] as String
            assertEquals("Zahlartwechsel: $stornoNumber / ${rebooked.billNumber}", audit["entity_name"])
            // after_state is JSON naming the three Belege — not a Kotlin toString of an internal class.
            val afterState = assertNotNull(audit["after_state"] as String?, "the row carries an after_state")
            val state =
                runCatching { Json.parseToJsonElement(afterState).jsonObject }
                    .getOrElse { throw AssertionError("after_state is not JSON: $afterState", it) }
            val stornoId = stornoOf(sale.billId).id
            assertEquals(sale.billId, state["rebookedBillId"]?.jsonPrimitive?.long)
            assertEquals(stornoId, state["stornoBillId"]?.jsonPrimitive?.long)
            assertEquals(stornoNumber, state["stornoBillNumber"]?.jsonPrimitive?.content)
            assertEquals(rebooked.billId, state["newBillId"]?.jsonPrimitive?.long)
            assertEquals(rebooked.billNumber, state["newBillNumber"]?.jsonPrimitive?.content)
            assertFalse("processData" in afterState, "the TSE payload is not audit state")
        }

    @Test
    fun `table taken by new guests is left alone`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val oldSessionId = bill(sale.billId).long("table_session")
            val tableId = db.sql.long("SELECT table_id FROM table_session WHERE table_session_id = ?", oldSessionId)
            val guests = db.seed.cashier(employeeNumber = "ZW_NEW", username = "zw_new")
            val newSessionId = db.seed.openSession(tableId, guests.id)

            val updates =
                runBlocking {
                    val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
                    NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
                    fixture.rebook(sale, request("23.00" to sale.cashTypeId))
                    generateSequence { out.tryReceive().getOrNull() }
                        .mapNotNull { (it as? OutgoingFrame.Event)?.event?.message as? NotificationDto.TableStatusUpdateDto }
                        .toList()
                }

            val table = db.sql.rows("SELECT table_status, current_table_session_id FROM r_table WHERE table_id = ?", tableId).single()
            assertEquals(newSessionId, table.longOrNull("current_table_session_id"), "the new guests keep their session")
            assertEquals(TableStatus.OCCUPIED.name, table["table_status"])
            assertEquals(true, sessionCompleted(oldSessionId), "the paid session stays completed")
            assertTrue(openLines(oldSessionId).isEmpty(), "every duplicated item was billed again")
            assertTrue(updates.none { it.tableId == tableId }, "no table-status update between Storno and Neubuchung: $updates")
        }

    @Test
    fun `training bill stays training`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val trainee = db.seed.manager(employeeNumber = "ZW_TRN", username = "zw_trn", trainingMode = true)
            val sale = fixture.closeSale(SaleSpec(closer = trainee))
            assertEquals(true, bill(sale.billId).boolOrNull("is_training"), "precondition: a training sale")
            db.seed.rows.update("employees", mapOf("training_mode" to false), mapOf("employee_id" to trainee.id))

            val rebooked = fixture.rebook(sale, request("23.00" to sale.cashTypeId))

            assertEquals(true, bill(rebooked.billId).boolOrNull("is_training"), "the Neubuchung copies the original's training flag")
        }

    @Test
    fun `a Neubuchung can itself be rebooked - its order-less items are handed back too`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val first = fixture.rebook(sale, request("23.00" to sale.cashTypeId))

            val second = fixture.rebook(sale.copy(billId = first.billId), request("23.00" to sale.cardTypeId))

            assertEquals(sale.billId, bill(first.billId).longOrNull("rebooks_bill_id"))
            assertEquals(first.billId, second.relations.rebooksBill?.billId)
            assertMoney("23.00", second.billAmount, "the second Neubuchung carries every item")
        }

    @Test
    fun `a plain Storno of a Neubuchung hands its items back to the session`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val rebooked = fixture.rebook(sale, request("23.00" to sale.cashTypeId))
            val sessionId = rebooked.tableSessionId

            fixture.storno(sale.copy(billId = rebooked.billId))

            val storno = stornoOf(rebooked.billId)
            assertMoney("-23.00", storno.money("bill_amount"), "Storno billAmount")
            assertMoney("-23.00", storno.money("paid_amount"), "Storno paidAmount")
            val open = openLines(sessionId)
            assertEquals(1, open.size, "the Neubuchung's (order-less, duplicated) item is open again")
            assertMoney("23.00", open.single(), "the reopened item's price")
            assertEquals(false, sessionCompleted(sessionId), "the session is reopened with its item")
        }

    // ------------------------------------------------------------------------------------------
    // 7: voucher legs — restored by the Storno, redeemed again by the Neubuchung
    // ------------------------------------------------------------------------------------------

    @Test
    fun `mistyped voucher number is corrected`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            seedVoucher("G2026-0001", "50.00")
            seedVoucher("G2026-0011", "50.00")
            val sale = fixture.closeSale(SaleSpec(tender = Tender.VOUCHER, voucherRedeem = listOf(redeem("G2026-0001", "23.00"))))
            assertMoney("27.00", remaining("G2026-0001"), "precondition: A was charged")

            val rebooked =
                fixture.rebook(sale, request("23.00" to sale.voucherTypeId, voucherRedeem = listOf(redeem("G2026-0011", "23.00"))))

            assertMoney("50.00", remaining("G2026-0001"), "A is restored by the Storno")
            assertMoney("27.00", remaining("G2026-0011"), "B is charged by the Neubuchung")
            val originalRedeem = redeemOfPayment(sale.billId)
            assertEquals(stornoOf(sale.billId).id, originalRedeem.longOrNull("reversed_by_bill_id"), "the original's redemption is reversed by the Storno")
            val newRedeem = redeemOfPayment(rebooked.billId)
            assertEquals("G2026-0011", newRedeem["voucher_number"])
            assertNull(newRedeem["reversed_by_bill_id"])
        }

    // ------------------------------------------------------------------------------------------
    // 8–9: promotions — re-applied as of the original's close
    // ------------------------------------------------------------------------------------------

    /** A 23.00 sale with a 10 % bill-wide promotion (2.30 off), paid 20.70 by card. */
    private fun closePromotedSale(): Pair<Sale, Long> {
        val promotionId = seedBillWidePromotion("10.00")
        val sale = fixture.closeSale(SaleSpec(paid = "20.70", promotionIds = listOf(promotionId)))
        assertMoney("2.30", bill(sale.billId).money("promotion_amount"), "precondition: promotion applied")
        return sale to promotionId
    }

    /** Ends [promotionId] at the original's close — valid then, over by now — and deactivates it. */
    private fun endPromotion(
        promotionId: Long,
        sale: Sale,
    ) {
        val closedAt =
            db.seed
                .read {
                    db.seed
                        .billRepositories()
                        .bills
                        .findRecord(sale.billId)!!
                }.endTime
        db.seed.updatePromotion(promotionId) { it.copy(validUntil = closedAt, isActive = false) }
        Thread.sleep(5)
    }

    @Test
    fun `promotion survives although it has ended`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val (sale, promotionId) = closePromotedSale()
            endPromotion(promotionId, sale)

            val rebooked = fixture.rebook(sale, request("20.70" to sale.cashTypeId))

            assertMoney("2.30", rebooked.promotionAmount, "the promotion is re-applied")
            assertEquals(listOf(promotionId), rebooked.promotions.map { it.promotionId })
            assertMoney("20.70", rebooked.payments.sumOf { BigDecimal(it.amount) }, "payments = billAmount − promotionAmount")
        }

    @Test
    fun `edited promotion is refused`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val (sale, promotionId) = closePromotedSale()
            endPromotion(promotionId, sale)
            db.seed.updatePromotion(promotionId) { it.copy(discountValue = Decimal.parse("20.00")) }

            assertRefused(PosErrorCode.BILL_REBOOK_PROMOTION_CHANGED, sale) {
                fixture.rebook(sale, request("20.70" to sale.cashTypeId))
            }
        }

    // ------------------------------------------------------------------------------------------
    // 10: auf Rechnung, both directions
    // ------------------------------------------------------------------------------------------

    @Test
    fun `auf Rechnung mis-click with only a draft invoice is fixed to card`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(SaleSpec(tender = Tender.RECEIVABLE))
            draftInvoiceFor(sale.billId)
            assertEquals(1L, invoicesFor(sale.billId), "precondition: a draft exists")

            val rebooked = fixture.rebook(sale, request("23.00" to sale.cardTypeId))

            assertEquals(0L, invoicesFor(sale.billId), "the draft goes with the Storno")
            val (paymentType, createsReceivable) = onlyPayment(rebooked.billId)
            assertEquals(sale.cardTypeId, paymentType)
            assertEquals(false, createsReceivable)
        }

    @Test
    fun `card sale rebooked to auf Rechnung can be invoiced`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)

            val rebooked = fixture.rebook(sale, request("23.00" to sale.receivableTypeId))

            assertEquals(true, onlyPayment(rebooked.billId).second)
            draftInvoiceFor(rebooked.billId)
            assertEquals(1L, invoicesFor(rebooked.billId), "the Neubuchung is a standing sale an invoice can describe")
        }

    // ------------------------------------------------------------------------------------------
    // 11: refusals — each rolls the whole transaction back
    // ------------------------------------------------------------------------------------------

    @Test
    fun `refused - an already stornoed bill`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            fixture.storno(sale)
            assertRefused(PosErrorCode.BILL_ALREADY_DELETED, sale) { fixture.rebook(sale, request("23.00" to sale.cashTypeId)) }
        }

    @Test
    fun `refused - the Storno bill itself`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            fixture.storno(sale)
            val storno = sale.copy(billId = stornoOf(sale.billId).id)
            assertRefused(PosErrorCode.BILL_NOT_A_STANDING_SALE, storno) { fixture.rebook(storno, request("23.00" to sale.cashTypeId)) }
        }

    @Test
    fun `refused - an original that was already rebooked`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            fixture.rebook(sale, request("23.00" to sale.cashTypeId))
            assertRefused(PosErrorCode.BILL_ALREADY_DELETED, sale) { fixture.rebook(sale, request("23.00" to sale.voucherTypeId)) }
        }

    @Test
    fun `refused - a closed business day`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            closeBusinessDay(sale.billId)
            val error = assertRefused(PosErrorCode.VALIDATION_FAILED, sale) { fixture.rebook(sale, request("23.00" to sale.cashTypeId)) }
            assertEquals(HttpStatusCode.Conflict, error.httpStatus, "the closed-day refusal deleteBill uses")
        }

    @Test
    fun `refused - an issued invoice`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val invoiceId = draftInvoiceFor(sale.billId)
            val issuer = db.seed.admin(employeeNumber = "ZW_I", username = "zw_issuer").id
            runBlocking { invoiceService().issue(invoiceId, issuer) }
            assertRefused(PosErrorCode.SALES_INVOICE_IMMUTABLE, sale) { fixture.rebook(sale, request("23.00" to sale.cashTypeId)) }
        }

    @Test
    fun `refused - a gift-voucher sale`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val product = db.sql.long("SELECT product_id FROM t_order_item WHERE bill_id = ? ORDER BY id LIMIT 1", sale.billId)
            db.seed.updateProduct(product) { it.copy(productNumber = "VOU") }
            assertRefused(PosErrorCode.BILL_REBOOK_UNSUPPORTED, sale) { fixture.rebook(sale, request("23.00" to sale.cashTypeId)) }
        }

    @Test
    fun `refused - a receivable clearing`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val invoiced = fixture.closeSale(TipRecipient.EMPLOYEE)
            val invoiceId = draftInvoiceFor(invoiced.billId)
            val clearing = fixture.closeSale(TipRecipient.EMPLOYEE)
            db.seed.rows.update("bill", mapOf("clears_sales_invoice_id" to invoiceId), mapOf("id" to clearing.billId))
            assertRefused(PosErrorCode.BILL_REBOOK_UNSUPPORTED, clearing) {
                fixture.rebook(clearing, request("23.00" to clearing.cashTypeId))
            }
        }

    @Test
    fun `refused - same tender, vouchers and tip`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            assertRefused(PosErrorCode.BILL_REBOOK_NO_CHANGE, sale) { fixture.rebook(sale, request("23.00" to sale.cardTypeId)) }
        }

    @Test
    fun `refused - payments that do not cover total plus tip`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            assertRefused(PosErrorCode.PAYMENT_TOTAL_MISMATCH, sale) {
                fixture.rebook(sale, request("24.00" to sale.cardTypeId, tips = "2.00"))
            }
        }

    @Test
    fun `refused - a negative tip`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            assertRefused(PosErrorCode.VALIDATION_FAILED, sale) { fixture.rebook(sale, request("22.00" to sale.cardTypeId, tips = "-1.00")) }
        }

    @Test
    fun `refused - the station account`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val station = db.seed.employee(EmployeeRole.TERMINAL_DEVICE, "ZW_ST", "zw_station")
            assertRefused(PosErrorCode.AUTH_FORBIDDEN, sale) {
                fixture.rebook(sale, request("23.00" to sale.cashTypeId), actorId = station.id.toString())
            }
        }

    @Test
    fun `refused after the Storno - the restored voucher and the Storno roll back together`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            seedVoucher("G2026-0001", "50.00")
            seedVoucher("G2026-0002", "10.00")
            val sale = fixture.closeSale(SaleSpec(tender = Tender.VOUCHER, voucherRedeem = listOf(redeem("G2026-0001", "23.00"))))

            // B holds 10.00 but is asked for 23.00: refused inside the Neubuchung, after the Storno
            // already gave A its 23.00 back — which the rollback must take away again.
            assertRefused(PosErrorCode.PAYMENT_AMOUNT_INVALID, sale, vouchers = listOf("G2026-0001", "G2026-0002")) {
                fixture.rebook(sale, request("23.00" to sale.voucherTypeId, voucherRedeem = listOf(redeem("G2026-0002", "23.00"))))
            }
        }

    // ------------------------------------------------------------------------------------------
    // 12: a TSE failure queues the Belege; the rebook stands
    // ------------------------------------------------------------------------------------------

    /** A device whose every signing attempt fails, as an unreachable TSE does. */
    private val failingDevice: TseSignProvider =
        Proxy.newProxyInstance(
            TseSignProvider::class.java.classLoader,
            arrayOf(TseSignProvider::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "checkHealth" ->
                    TseDto.HealthCheckResultDto(
                        healthy = false,
                        initialized = true,
                        validTime = true,
                        passedSelfTest = true,
                        remainingSignatures = 1_000L,
                        availableCapacity = 1_000L,
                    )
                "isConnected" -> false
                "getCachedMode" -> "SIMULATION"
                "toString" -> "FailingDevice"
                "hashCode" -> 0
                "equals" -> false
                else -> throw PosException(PosErrorCode.TSE_UNREACHABLE, HttpStatusCode.FailedDependency, "TSE unreachable (test)")
            }
        } as TseSignProvider

    private fun serviceWithFailingTse(): BillServiceImpl {
        val koin = GlobalContext.get()
        return BillServiceRig.billService(
            mapOf(
                SaleSigningGateway::class.java to
                    TseSaleSigningGateway(
                        tseServiceFactory =
                            TseServiceFactory(
                                failingDevice,
                                TseVorgangSigner(failingDevice, koin.get(), koin.get(), koin.get(), koin.get()),
                            ),
                        tseSigningQueueService = koin.get(),
                        configManager = ShopConfigurationManager,
                        lateSigningRepository = koin.get(),
                        transactionAudit = koin.get(),
                    ),
            ),
        )
    }

    @Test
    fun `TSE failure under FAIL - rebook stays committed, both signings attempted, Storno error thrown`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            runBlocking {
                ShopConfigurationManager.setTseConfig(
                    TseConfigDto.TseConfig(mode = TseMode.SIMULATION, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.FAIL),
                )
            }
            try {
                val error =
                    assertFailsWith<PosException> {
                        runBlocking {
                            serviceWithFailingTse().rebookBill(
                                sale.closerId,
                                deviceId,
                                sale.billId.toString(),
                                request("23.00" to sale.cashTypeId),
                                fixture.capabilitiesOf(sale.closerId),
                            )
                        }
                    }

                assertEquals(PosErrorCode.TSE_SIGNING_FAILED, error.code)
                assertTrue(error.message!!.contains("reversal bill"), "the Storno's failure is the one thrown: ${error.message}")
                val suppressed = error.suppressed.filterIsInstance<PosException>().singleOrNull()
                assertNotNull(suppressed, "the Neubuchung's failure rides along")
                assertTrue(!suppressed.message!!.contains("reversal"), "the suppressed error is the Neubuchung's: ${suppressed.message}")
                val storno = stornoOf(sale.billId)
                val neubuchung = db.sql.rows("SELECT * FROM bill WHERE rebooks_bill_id = ?", sale.billId).single()
                assertEquals(TseSigningStatus.FAILED.name, storno["tse_signing_status"], "the Storno's signing was attempted")
                assertEquals(TseSigningStatus.FAILED.name, neubuchung["tse_signing_status"], "the Neubuchung's signing was attempted too")
                assertNotNull(bill(sale.billId)["deleting_reason"], "the rebook stays committed")
            } finally {
                runBlocking { ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420")) }
            }
        }

    @Test
    fun `TSE failure queues the Storno and the new bill`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            runBlocking {
                ShopConfigurationManager.setTseConfig(
                    TseConfigDto.TseConfig(mode = TseMode.SIMULATION, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
                )
            }
            try {
                val rebooked =
                    runBlocking {
                        serviceWithFailingTse().rebookBill(
                            sale.closerId,
                            deviceId,
                            sale.billId.toString(),
                            request("23.00" to sale.cashTypeId),
                            fixture.capabilitiesOf(sale.closerId),
                        )
                    }

                val stornoId = stornoOf(sale.billId).id
                val queued = db.sql.strings("SELECT reference_id FROM tse_signing_queue").toSet()
                assertTrue(stornoId.toString() in queued, "the Storno is queued for Nachsignierung: $queued")
                assertTrue(rebooked.billId.toString() in queued, "the Neubuchung is queued for Nachsignierung: $queued")
                assertNull(bill(rebooked.billId)["tse_transaction_id"], "nothing was signed")
                assertEquals(TseSigningStatus.PENDING.name, bill(rebooked.billId)["tse_signing_status"], "enqueue marks the bill PENDING")
                assertEquals(TseSigningStatus.PENDING.name, bill(stornoId)["tse_signing_status"], "enqueue marks the Storno PENDING")
            } finally {
                runBlocking { ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420")) }
            }
        }

    // ------------------------------------------------------------------------------------------
    // 13: the tip goes down only with BILL_VOID (user decision A)
    // ------------------------------------------------------------------------------------------

    private fun cashierId(): String =
        db.seed
            .cashier(employeeNumber = "ZW_C", username = "zw_cashier")
            .id
            .toString()

    @Test
    fun `a cashier may not lower an owner tip - 403, nothing written`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.OWNER, originalTip = "2.00")
            val cashier = cashierId()
            assertTrue(Capability.BILL_VOID !in fixture.capabilitiesOf(cashier), "precondition: a cashier cannot storno")

            val error =
                assertRefused(PosErrorCode.BILL_REBOOK_TIP_DECREASE_FORBIDDEN, sale) {
                    fixture.rebook(sale, request("23.00" to sale.cardTypeId, tips = "0.00"), actorId = cashier)
                }
            assertEquals(HttpStatusCode.Forbidden, error.httpStatus)
        }

    @Test
    fun `a manager may lower the tip`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.OWNER, originalTip = "2.00")
            val manager =
                db.seed
                    .manager(employeeNumber = "ZW_MG", username = "zw_mg")
                    .id
                    .toString()
            assertTrue(Capability.BILL_VOID in fixture.capabilitiesOf(manager), "precondition: a manager may storno")

            val rebooked = fixture.rebook(sale, request("23.00" to sale.cardTypeId, tips = "0.00"), actorId = manager)

            assertMoney("0.00", rebooked.tips, "the tip is gone")
            assertMoney("23.00", rebooked.paidAmount, "paid")
        }

    @Test
    fun `a cashier may raise the tip`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.OWNER, originalTip = "2.00")

            val rebooked = fixture.rebook(sale, request("26.00" to sale.cardTypeId, tips = "3.00"), actorId = cashierId())

            assertMoney("3.00", rebooked.tips, "the raised tip")
        }

    @Test
    fun `a cashier may keep the tip and change only the method`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.OWNER, originalTip = "2.00")

            val rebooked = fixture.rebook(sale, request("25.00" to sale.cashTypeId, tips = "2.00"), actorId = cashierId())

            assertMoney("2.00", rebooked.tips, "the kept tip")
            assertEquals(listOf(sale.cashTypeId), rebooked.payments.map { it.paymentTypeId })
        }

    // ------------------------------------------------------------------------------------------
    // 14: a kept voucher leg — restored by the Storno, redeemed again by the Neubuchung
    // ------------------------------------------------------------------------------------------

    @Test
    fun `keeping the same voucher leaves its balance unchanged overall`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            seedVoucher("G2026-0021", "50.00")
            val sale = fixture.closeSale(SaleSpec(tender = Tender.VOUCHER, voucherRedeem = listOf(redeem("G2026-0021", "23.00"))))
            assertMoney("27.00", remaining("G2026-0021"), "precondition: charged by the sale")

            // The voucher leg is kept as it stands; only a 2.00 tip is added on card.
            val rebooked =
                fixture.rebook(
                    sale,
                    request(
                        "23.00" to sale.voucherTypeId,
                        "2.00" to sale.cardTypeId,
                        tips = "2.00",
                        voucherRedeem = listOf(redeem("G2026-0021", "23.00")),
                    ),
                )

            assertMoney("27.00", remaining("G2026-0021"), "restored by the Storno, charged again by the Neubuchung")
            val originalRedeem = redeemOfPayment(sale.billId)
            assertEquals(stornoOf(sale.billId).id, originalRedeem.longOrNull("reversed_by_bill_id"), "the original redemption is reversed")
            val newRedeem = redeemOfPayment(rebooked.billId)
            assertEquals("G2026-0021", newRedeem["voucher_number"])
            assertMoney("23.00", newRedeem.money("redeem_amount"), "the Neubuchung redeems the same amount")
            assertNull(newRedeem["reversed_by_bill_id"], "the new redemption stands")
        }

    // ------------------------------------------------------------------------------------------
    // 15: the till's isRebookable — an ISSUED invoice hides the action, a draft does not
    // ------------------------------------------------------------------------------------------

    private fun isRebookable(billId: Long): Boolean = db.seed.billResponse(billId).isRebookable

    @Test
    fun `isRebookable is true with only a draft invoice and false once it is issued`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val invoiceId = draftInvoiceFor(sale.billId)
            assertTrue(isRebookable(sale.billId), "a draft goes with the Storno, so the rebook is offered")

            val issuer = db.seed.admin(employeeNumber = "ZW_I2", username = "zw_issuer2").id
            runBlocking { invoiceService().issue(invoiceId, issuer) }

            assertTrue(!isRebookable(sale.billId), "an issued invoice refuses the rebook, so the till hides it")
        }

    private fun isDeletable(billId: Long): Boolean = db.seed.billResponse(billId).isDeletable

    @Test
    fun `isDeletable is true with only a draft invoice and false once it is issued`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
            val invoiceId = draftInvoiceFor(sale.billId)
            assertTrue(isDeletable(sale.billId), "a draft goes with the Storno, so the Storno is offered")

            val issuer = db.seed.admin(employeeNumber = "ZW_I3", username = "zw_issuer3").id
            runBlocking { invoiceService().issue(invoiceId, issuer) }

            assertTrue(!isDeletable(sale.billId), "deleteBill refuses an issued invoice, so the till hides the Storno")
        }

    // ------------------------------------------------------------------------------------------
    // 16: a promotion that no longer applies as of the original's close
    // ------------------------------------------------------------------------------------------

    @Test
    fun `a promotion moved to start after the sale is refused as changed`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            val (sale, promotionId) = closePromotedSale()
            val closedAt =
                db.seed
                    .read {
                        db.seed
                            .billRepositories()
                            .bills
                            .findRecord(sale.billId)!!
                    }.endTime
            db.seed.updatePromotion(promotionId) { it.copy(validFrom = closedAt.toJavaLocalDateTime().plusMinutes(1).toKotlinLocalDateTime()) }

            assertRefused(PosErrorCode.BILL_REBOOK_PROMOTION_CHANGED, sale) {
                fixture.rebook(sale, request("20.70" to sale.cashTypeId))
            }
        }

    // ------------------------------------------------------------------------------------------
    // 17: a Beleg from before the item-promotion cap, whose stacked Aktionen took an item below zero
    // ------------------------------------------------------------------------------------------

    private var itemPromotionSeq = 0

    /** An ITEM_SPECIFIC FIXED promotion for the sale's product, as the RebookFixture factory wants it. */
    private fun itemFixedPromotion(amount: String): (Long) -> Long =
        { productId ->
            val n = ++itemPromotionSeq
            val author = db.seed.admin(employeeNumber = "PROMO_I$n", username = "promo_i$n")
            val now = currentTimeStamp()
            db.seed.promotion(
                name = "$amount € auf den Artikel",
                discountType = DiscountType.FIXED_AMOUNT,
                discountValue = amount,
                scope = PromotionScope.ITEM_SPECIFIC,
                createdBy = author.id,
                targetProductId = productId,
                validFrom = now.toJavaLocalDateTime().minusSeconds(60).toKotlinLocalDateTime(),
                validUntil = now.toJavaLocalDateTime().plusSeconds(600).toKotlinLocalDateTime(),
            )
        }

    @Test
    fun `a pre-cap bill whose stacked item promotions over-deducted an item is refused as changed`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, fixtureDeviceId)
            // Today the second 8.00 promotion on the 10.00 item takes only 2.00. Rewrite the stored bill to
            // what a Beleg signed before that cap holds: 8.00 + 8.00 = 16.00 off, -6.00 at 19 %, paid 14.00.
            val sale =
                fixture.closeSale(
                    SaleSpec(
                        items = listOf("10.00" to 0, "20.00" to 1),
                        paid = "20.00",
                        itemPromotions = listOf(0 to itemFixedPromotion("8.00"), 0 to itemFixedPromotion("8.00")),
                    ),
                )
            // The stored bill rewritten to the historic shape through the row builder (no service writes it).
            val rows = db.sql.rows("SELECT id, deducted_amount FROM bill_promotion WHERE bill_id = ? ORDER BY id", sale.billId)
            assertMoney("2.00", rows[1].money("deducted_amount"), "precondition: the cap took only what was left")
            val rowsBuilder = db.seed.rows
            rowsBuilder.update("bill_promotion", mapOf("deducted_amount" to BigDecimal("8.00")), mapOf("id" to rows[1].id))
            rowsBuilder.update("bill", mapOf("promotion_amount" to BigDecimal("16.00"), "paid_amount" to BigDecimal("14.00")), mapOf("id" to sale.billId))
            rowsBuilder.update("payment", mapOf("amount" to BigDecimal("14.00")), mapOf("bill_id" to sale.billId))
            val row19 =
                db.sql.long(
                    "SELECT d.id FROM bill_vat_detail d JOIN vat v ON v.id = d.vat_id WHERE d.bill_id = ? AND CAST(v.vat_rate AS DECIMAL(5, 4)) = 0.19",
                    sale.billId,
                )
            rowsBuilder.update(
                "bill_vat_detail",
                mapOf("total_amount" to BigDecimal("-6.00"), "net_amount" to BigDecimal("-5.04"), "vat_amount" to BigDecimal("-0.96")),
                mapOf("id" to row19),
            )

            // Replaying the promotions now deducts 10.00, not the 16.00 the Beleg carries: refused, never
            // re-signed with a different discount. The operator stornos and bills again.
            assertRefused(PosErrorCode.BILL_REBOOK_PROMOTION_CHANGED, sale) {
                fixture.rebook(sale, request("14.00" to sale.cashTypeId))
            }
        }
}
