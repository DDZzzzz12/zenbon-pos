package org.example.project.testutils.seed.platform

import kotlinx.datetime.LocalDateTime
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.TestSeed
import java.math.BigDecimal
import java.util.UUID

// Closing fixtures on [TestSeed] (step 5 S4g). A Z-Bon is only ever written by the closing itself, under its locks and
// with its signing, so a closing with a chosen window is a fiscal fixture for the row builder (decision D4).

/**
 * `TestData.createZBon`: a closed Z-Bon of shop [shopId] by [employeeId] over `[start, end]` with number [nummer], every
 * amount and count zero and no Stammdaten snapshot, stamped [createdAt] (the window's end, as the old fixture did);
 * the columns `ZBon.new` set, nothing else. Its id.
 */
fun TestSeed.zBon(
    shopId: Long,
    employeeId: UUID,
    start: LocalDateTime,
    end: LocalDateTime,
    nummer: Long,
    createdAt: LocalDateTime = end,
): Long =
    rows.insert(
        "zbon",
        "shop_info_id" to shopId,
        "employee_id" to employeeId,
        "start_time" to start,
        "end_time" to end,
        "cancelled_amount" to BigDecimal.ZERO,
        "total_discounts" to BigDecimal.ZERO,
        "total_pos_revenue" to BigDecimal.ZERO,
        "admin_tip_revenue" to BigDecimal.ZERO,
        "opening_balance" to BigDecimal.ZERO,
        "expenses" to BigDecimal.ZERO,
        "cash_revenue" to BigDecimal.ZERO,
        "closing_balance" to BigDecimal.ZERO,
        "created_at" to createdAt,
        "training_revenue" to BigDecimal.ZERO,
        "training_bill_count" to 0,
        "refund_amount" to BigDecimal.ZERO,
        "storno_bill_count" to 0,
        "zbon_nummer" to nummer,
    )

/** [zBon] for [shop] by [employee], as a row handle (the statistics tests' `TestData.createZBon(shop, employee, …)`). */
fun TestSeed.zBonRef(
    shop: ShopInfoRecord,
    employee: EmployeeRecord,
    start: LocalDateTime,
    end: LocalDateTime,
    nummer: Long,
): RowRef = RowRef(zBon(shop.shopId, employee.id, start, end, nummer))
