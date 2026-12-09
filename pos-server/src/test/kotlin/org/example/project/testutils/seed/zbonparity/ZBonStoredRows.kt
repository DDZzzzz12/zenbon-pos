package org.example.project.testutils.seed.zbonparity

import kotlinx.datetime.LocalDateTime
import org.example.project.features.zBon.domain.models.EmployeeZBonPaymentBreakdownRecord
import org.example.project.features.zBon.domain.models.EmployeeZBonSummaryRecord
import org.example.project.features.zBon.domain.models.TaxGroupRecord
import org.example.project.features.zBon.domain.models.ZBonPaymentSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonPromotionSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.models.ZBonStammTerminalRecord
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.services.asLocalDateTime
import java.math.BigDecimal
import java.util.UUID

// The stored Z-Bon rows read in plain SQL and built into the record types by column name (step 5 S4q). This is the
// reference the bridge tests used to take from the `ZBon` entity family (`ZBon.findById(..).toRecord()`): the same
// rows read by a path that shares nothing with the repositories under test.

private fun Map<String, Any?>.long(column: String): Long = (getValue(column) as Number).toLong()

private fun Map<String, Any?>.int(column: String): Int = (getValue(column) as Number).toInt()

private fun Map<String, Any?>.text(column: String): String? = get(column) as String?

private fun Map<String, Any?>.decimal(column: String): BigDecimal = (getValue(column) as? BigDecimal) ?: BigDecimal(getValue(column).toString())

private fun Map<String, Any?>.uuid(column: String): UUID = getValue(column).let { it as? UUID ?: UUID.fromString(it.toString()) }

private fun Map<String, Any?>.time(column: String): LocalDateTime? = get(column).asLocalDateTime()

/** Closing [id] as stored, or null. */
fun TestSql.zBonRow(id: Long): ZBonRecord? = rows("SELECT * FROM zbon WHERE zbon_id = ?", id).singleOrNull()?.toZBon()

/** Every closing, by id. */
fun TestSql.zBonRows(): List<ZBonRecord> = rows("SELECT * FROM zbon ORDER BY zbon_id").map { it.toZBon() }

private fun Map<String, Any?>.toZBon() =
    ZBonRecord(
        id = long("zbon_id"),
        shopInfoId = long("shop_info_id"),
        employeeId = uuid("employee_id"),
        startTime = time("start_time")!!,
        endTime = time("end_time")!!,
        cancelledAmount = decimal("cancelled_amount"),
        totalDiscounts = decimal("total_discounts"),
        totalPromotions = decimal("total_promotions"),
        totalPosRevenue = decimal("total_pos_revenue"),
        totalReceivableCleared = decimal("total_receivable_cleared"),
        adminTipRevenue = decimal("admin_tip_revenue"),
        openingBalance = decimal("opening_balance"),
        expenses = decimal("expenses"),
        cashRevenue = decimal("cash_revenue"),
        closingBalance = decimal("closing_balance"),
        createdAt = time("created_at")!!,
        trainingRevenue = decimal("training_revenue"),
        trainingBillCount = int("training_bill_count"),
        refundAmount = decimal("refund_amount"),
        stornoBillCount = int("storno_bill_count"),
        rebookStornoCount = int("rebook_storno_count"),
        rebookStornoAmount = decimal("rebook_storno_amount"),
        zbonNummer = long("zbon_nummer"),
        stammName = text("stamm_name"),
        stammStrasse = text("stamm_strasse"),
        stammPlz = text("stamm_plz"),
        stammOrt = text("stamm_ort"),
        stammLand = text("stamm_land"),
        stammStnr = text("stamm_stnr"),
        stammUstId = text("stamm_ustid"),
        stammKasseSnapshotAt = time("stamm_kasse_snapshot_at"),
        stammKasseBrand = text("stamm_kasse_brand"),
        stammKasseModell = text("stamm_kasse_modell"),
        stammKasseSwBrand = text("stamm_kasse_sw_brand"),
        stammKasseSwVersion = text("stamm_kasse_sw_version"),
    )

/** The terminals snapshotted into closing [zBonId], by id. */
fun TestSql.stammTerminalRows(zBonId: Long): List<ZBonStammTerminalRecord> =
    rows("SELECT * FROM zbon_stamm_terminals WHERE zbon_id = ? ORDER BY id", zBonId).map {
        ZBonStammTerminalRecord(
            id = it.long("id"),
            zBonId = it.long("zbon_id"),
            terminalId = it.text("terminal_id")!!,
            terminalBrand = it.text("terminal_brand"),
            terminalModell = it.text("terminal_modell"),
            terminalSeriennr = it.text("terminal_seriennr"),
            terminalSwBrand = it.text("terminal_sw_brand")!!,
            terminalSwVersion = it.text("terminal_sw_version"),
        )
    }

fun TestSql.taxGroupRows(zBonId: Long): List<TaxGroupRecord> =
    rows("SELECT * FROM tax_group WHERE zbon_id = ? ORDER BY id", zBonId).map {
        TaxGroupRecord(it.long("id"), it.long("zbon_id"), it.text("vat_id")!!, it.decimal("net_amount"), it.decimal("tax_amount"), it.decimal("gross_amount"))
    }

fun TestSql.paymentSummaryRows(zBonId: Long): List<ZBonPaymentSummaryRecord> =
    rows("SELECT * FROM zbon_payment_summary WHERE zbon_id = ? ORDER BY id", zBonId).map {
        ZBonPaymentSummaryRecord(it.long("id"), it.long("zbon_id"), it.long("payment_type_name"), it.text("currency")!!, it.decimal("amount"))
    }

fun TestSql.promotionSummaryRows(zBonId: Long): List<ZBonPromotionSummaryRecord> =
    rows("SELECT * FROM zbon_promotion_summary WHERE zbon_id = ? ORDER BY id", zBonId).map {
        ZBonPromotionSummaryRecord(
            it.long("id"),
            it.long("zbon_id"),
            it.long("promotion_id"),
            it.text("promotion_name")!!,
            it.text("discount_type")!!,
            it.int("times_applied"),
            it.decimal("total_deducted"),
            it.time("created_at")!!,
        )
    }

fun TestSql.employeeSummaryRows(zBonId: Long): List<EmployeeZBonSummaryRecord> =
    rows("SELECT * FROM employee_zbon_summary WHERE z_bon_id = ? ORDER BY id", zBonId).map { it.toEmployeeSummary() }

fun TestSql.employeeSummaryRow(id: Long): EmployeeZBonSummaryRecord = rows("SELECT * FROM employee_zbon_summary WHERE id = ?", id).single().toEmployeeSummary()

private fun Map<String, Any?>.toEmployeeSummary() =
    EmployeeZBonSummaryRecord(long("id"), long("z_bon_id"), uuid("employee_id"), decimal("tips"), decimal("total_revenue"), time("created_at")!!)

fun TestSql.breakdownRows(summaryId: Long): List<EmployeeZBonPaymentBreakdownRecord> =
    rows("SELECT * FROM employee_zbon_payment_breakdown WHERE employee_zbon_summary_id = ? ORDER BY id", summaryId).map {
        EmployeeZBonPaymentBreakdownRecord(
            it.long("id"),
            it.long("employee_zbon_summary_id"),
            it.long("payment_type_id"),
            it.text("currency")!!,
            it.decimal("amount"),
        )
    }
