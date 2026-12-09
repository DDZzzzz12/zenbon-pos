package org.example.project.features.zBon

import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.fiscalgolden.FiscalGoldenScenario
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.voucher.mapper.toResponse
import org.example.project.features.voucher.mapper.toSummeryResponse
import org.example.project.features.zBon.data.service.ZBonViews
import org.example.project.features.zBon.domain.ZBonOwnerTipRule
import org.example.project.features.zBon.domain.models.NewEmployeeZBonPaymentBreakdown
import org.example.project.features.zBon.domain.models.NewEmployeeZBonSummary
import org.example.project.features.zBon.domain.models.NewTaxGroup
import org.example.project.features.zBon.domain.models.NewZBonPaymentSummary
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository
import org.example.project.features.zBon.mapper.toResponseDto
import org.example.project.testutils.seed.FiscalRows
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.zbonparity.ParityJson
import org.example.project.testutils.seed.zbonparity.ParityLines
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import java.io.File
import java.math.BigDecimal
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Z-Bon report read as records ([ZBonViews] + `ZBonView.toResponseDto`) equals what base's entity report answered
 * for every `withKassenBuchData` x `withTipPayouts` combination (step 5 S4q: the entity report, `BaseZBonMapper`, no
 * longer runs here; its answers were recorded once from the H2/Exposed run at `c01ede19b` into
 * `zbon-parity/zbon-view.expected.tsv`, one line per DTO field).
 *
 * Two closings: the fiscal golden scenario's day (vouchers, a redemption, promotions, three VAT rates, Kassenbuch
 * entries, tip positions) and a hand-made legacy one ([ZBonOwnerTipRule.isLegacyClosing]: its admin summary carries the
 * owner tip) with a breakdown, a VAT group, a payment summary and a redemption without a voucher row. The voucher
 * mappers' record overloads are recorded the same way. Wall-clock times of the hand-made closing and the random
 * employee UUIDs are masked in the record.
 */
@Tag("testdb")
class ZBonViewParityTest {
    @TempDir
    lateinit var docRoot: File

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    @Test
    fun `the record report equals base's entity report for every read combination`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            val seed = result.seed
            val legacyId = seedLegacyClosing(seed, result.sql)
            val rec = ParityLines()
            seed.read {
                val roles = koin<EmployeeRepository>()
                val summaries = koin<ZBonSummaryRepository>()
                val records = koin<ZBonRecordRepository>()

                fun legacyClosing(id: Long): Boolean =
                    summaries.employeeSummariesOf(id).let { s ->
                        ZBonOwnerTipRule.isLegacyClosing(checkNotNull(records.findById(id)), s) { roles.getEmployeeById(it)!!.role }
                    }
                assertFalse(legacyClosing(result.closing.id), "the scenario closing is a current one")
                assertTrue(legacyClosing(legacyId), "the hand-made closing is legacy")

                val scenario = report(rec, "scenario", result.closing.id)
                assertTrue(scenario.vouchers.orEmpty().isNotEmpty(), "the scenario closing sold a voucher")
                assertTrue(scenario.voucherRedeems.orEmpty().isNotEmpty(), "the scenario closing redeemed one")
                assertTrue(scenario.kassenbuchSummaryDto.orEmpty().size > 1, "Kassenbuch entries")
                assertTrue(scenario.tipPayouts.isNotEmpty(), "tip positions")
                assertTrue(scenario.promotionBreakdown.orEmpty().isNotEmpty(), "promotions")
                assertTrue(scenario.vatGroups.orEmpty().size > 1, "several VAT rates")
                assertTrue(scenario.employeeSummaries.orEmpty().any { it.paymentBreakdown.isNotEmpty() }, "breakdowns")

                val legacy = report(rec, "legacy", legacyId)
                assertTrue(legacy.employeeSummaries.orEmpty().any { it.ownerTip }, "a legacy admin summary carries the owner tip")
                assertNull(
                    legacy.voucherRedeems
                        .orEmpty()
                        .single()
                        .remainingValue,
                    "a redemption without a voucher row",
                )

                voucherMappers(rec, "scenario", result.closing.id, maskTimes = false)
                voucherMappers(rec, "legacy", legacyId, maskTimes = true)
            }
            rec.assertEqualsRecorded("zbon-view.expected.tsv")
        }

    /** Every combination for closing [id], rendered under [label]; returns the full report (Kassenbuch and tip payouts). */
    private fun report(
        rec: ParityLines,
        label: String,
        id: Long,
    ): ZBonDto.ZBonResponseDto {
        val views = koin<ZBonViews>()
        var full: ZBonDto.ZBonResponseDto? = null
        for (withKassenbuch in listOf(false, true)) {
            for (withTipPayouts in listOf(false, true)) {
                val dto = checkNotNull(views.load(id, withKassenbuch, withTipPayouts)).toResponseDto(CURRENCY)
                ParityJson.put(rec, "$label.kb$withKassenbuch.tp$withTipPayouts", ZBonDto.ZBonResponseDto.serializer(), dto, label == "legacy")
                if (withKassenbuch && withTipPayouts) full = dto
            }
        }
        return checkNotNull(full)
    }

    private fun voucherMappers(
        rec: ParityLines,
        label: String,
        id: Long,
        maskTimes: Boolean,
    ) {
        val vouchers = koin<VoucherRepository>()
        val employees = koin<EmployeeRepository>()
        val payments = koin<PaymentRepository>()
        vouchers.byZBon(id).forEach { record ->
            val employeeNumber = employees.employeeNumbersByIds(listOfNotNull(record.employeeId)).getValue(record.employeeId!!)
            ParityJson.put(rec, "$label.voucher${record.id}", VoucherDto.VoucherSummeryDto.serializer(), record.toSummeryResponse(employeeNumber), maskTimes)
        }
        koin<VoucherRedeemRepository>().byZBon(id).forEach { redeem ->
            val remaining = redeem.voucherId?.let { vouchers.remainingValuesOf(listOf(it))[it] }
            val billId = payments.billIdsOf(listOf(redeem.paymentId)).getValue(redeem.paymentId)
            ParityJson.put(rec, "$label.redeem${redeem.id}", VoucherDto.RedeemVoucherResponse.serializer(), redeem.toResponse(billId, remaining), maskTimes)
        }
    }

    /**
     * A closing made by hand after the scenario: `adminTip` equals the admin summary's tip, so it renders as legacy.
     * It carries a breakdown on each summary, one VAT group, one payment summary and a redemption with no voucher row.
     * The H2 test took the first ADMIN and the first non-ADMIN employee: the scenario's `admin` and the terminal device.
     */
    private fun seedLegacyClosing(
        seed: TestSeed,
        sql: TestSql,
    ): Long {
        val rows = FiscalRows(seed.rows)
        val admin = seed.employeeByUsername("admin").id
        val other = seed.employeeByUsername(TerminalEmployee.USERNAME).id
        val cash = seed.paymentTypeByName("Cash_GOLD").id
        val closing = rows.zBonFullDay(seed.firstShop().shopId, admin, nummer = 100L)
        rows.updateZBon(closing, "admin_tip_revenue" to BigDecimal("2.5000"))
        seed.write {
            val summaries = seed.repository<ZBonSummaryRepository>()
            listOf(admin to "2.5000", other to "1.2500").forEach { (employee, tip) ->
                val summary =
                    summaries.insertEmployeeSummary(
                        NewEmployeeZBonSummary(closing, employee, BigDecimal(tip), BigDecimal("40.0000"), currentTimeStamp()),
                    )
                summaries.insertBreakdowns(listOf(NewEmployeeZBonPaymentBreakdown(summary, cash, CURRENCY, BigDecimal("40.0050"))))
            }
            summaries.insertTaxGroups(listOf(NewTaxGroup(closing, "A", BigDecimal("33.6100"), BigDecimal("6.3900"), BigDecimal("40.0000"))))
            summaries.insertPaymentSummaries(listOf(NewZBonPaymentSummary(closing, cash, CURRENCY, BigDecimal("80.0000"))))
        }
        val payment = sql.long("SELECT min(id) FROM payment")
        rows.voucherRedeem(payment, BigDecimal("5.00"), currentTimeStamp(), VoucherSourceType.values().last(), "LEGACY-0001", zBonId = closing)
        return closing
    }

    private companion object {
        const val CURRENCY = "EUR"
    }
}
