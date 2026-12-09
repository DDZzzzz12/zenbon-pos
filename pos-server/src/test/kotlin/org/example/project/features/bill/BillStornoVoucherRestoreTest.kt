package org.example.project.features.bill

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.models.NewVoucherRedeem
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.money.Decimal
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicPayment
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A Storno of a bill paid by an INTERNAL voucher, through the real `DELETE /api/v1/bills/{id}`:
 * the voucher balance is restored exactly once and the redemption is stamped `reversedByBill` with
 * the reverse bill — the stamp the Z-Bon and the DSFinV-K export read.
 */
@Tag("testdb")
@DisplayName("Storno of a voucher-paid bill restores the voucher once")
class BillStornoVoucherRestoreTest {
    // Matches the fiscal+registered Terminal seeded below, so DELETE /api/v1/bills/{id} clears the
    // terminal-capability ceiling.
    private val deviceId = "storno-voucher-restore-device"

    // BillNumberTracker is a JVM-global singleton; deleteBill reserves a reverse-bill number that is
    // only released on failure, so a leaked reservation would collide with the next test.
    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    /** Ids created by [setupBillPaidByVoucher], readable inside the test body. */
    private data class VoucherFixture(
        val billId: Long,
        val voucherTypeId: Long,
        val cashTypeId: Long,
        val voucherId: Long,
    )

    private var voucherFixture: VoucherFixture? = null

    private lateinit var db: TestDbScope

    /**
     * On TestDb (step 5 S4e): the paid bill and its payment are rows of the row builder (a historic bill no service
     * wrote), the voucher and its redemption go through `VoucherRepository` and `VoucherRedeemRepository`.
     */
    private fun TestDbScope.setupBillPaidByVoucher() {
        this@BillStornoVoucherRestoreTest.db = this
        val admin = seed.admin()
        seed.shop()
        val vats = seed.defaultVatRates()
        val cash = seed.paymentType("Cash", isCash = true)
        val voucherType = seed.paymentType("Voucher", isCash = false, isVoucher = true)
        val tws = seed.tableWithSession("SVR1")
        val category = seed.category("Voucher Cat")
        val product = seed.product(category.id, "Voucher Product", "VCH001")

        seed.fiscalTerminal(deviceId, "TERM-TEST-SVR1")

        val now = currentTimeStamp()
        val bill = seed.historicBill(BillRow(admin.id, tws.sessionId, "SVR-1", "30.00", "30.00", now, now))
        val payment = seed.historicPayment(bill, voucherType.id, "30.00", now)
        val voucherItem = seed.orderLine(tws.sessionId, product.id, vats[0], "30.00", status = ItemStatus.PAID)
        val voucher =
            seed.write {
                val vouchers = seed.repository<VoucherRepository>()
                val created = vouchers.create(NewVoucher("G2026-0001", voucherItem, Decimal.parse("30.00")))
                check(vouchers.compareAndSetBalance(created.id, Decimal.parse("30.00"), Decimal.ZERO, now))
                seed.repository<VoucherRedeemRepository>().create(
                    NewVoucherRedeem(created.id, payment, Decimal.parse("30.00"), VoucherSourceType.INTERNAL, "G2026-0001"),
                )
                created.id
            }
        voucherFixture = VoucherFixture(bill, voucherType.id, cash.id, voucher)
    }

    @Test
    fun `real deleteBill on a voucher bill stamps reversedByBill and restores once`() =
        testDbApp(
            setupData = { it.setupBillPaidByVoucher() },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val f = voucherFixture!!

            // Storno the voucher-paid bill through the real deleteBill path: it must restore the voucher
            // balance once, clear fullyRedeemedAt, and stamp the redemption's reversedByBill with the
            // created reverse bill.
            val delete = client.delete("/api/v1/bills/${f.billId}?reason=test") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, delete.status, "body: ${delete.bodyAsText()}")

            val voucher = db.sql.rows("SELECT remaining_value, fully_redeemed_at FROM voucher WHERE id = ?", f.voucherId).single()
            val remaining = voucher.decimal("remaining_value")
            assertEquals(0, remaining.compareTo(BigDecimal("30.00")), "voucher restored exactly once (expected 30.00): actual=$remaining")
            assertNull(voucher["fully_redeemed_at"])

            val reverseBill = db.sql.long("SELECT id FROM bill WHERE deleted_bill_id = ?", f.billId)
            val reversedBy =
                db.sql
                    .rows(
                        "SELECT r.reversed_by_bill_id FROM voucher_redeem r JOIN payment p ON p.id = r.payment_id WHERE p.bill_id = ?",
                        f.billId,
                    ).single()
                    .longOrNull("reversed_by_bill_id")
            assertEquals(reverseBill, reversedBy)
        }
}
