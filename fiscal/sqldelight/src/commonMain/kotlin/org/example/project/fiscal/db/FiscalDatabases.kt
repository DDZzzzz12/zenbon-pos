package org.example.project.fiscal.db

import app.cash.sqldelight.db.SqlDriver
import org.example.project.db.adapters.DecimalTextAdapter
import org.example.project.db.adapters.LocalDateTextAdapter
import org.example.project.db.adapters.LocalDateTimeTextAdapter

/**
 * Builds a [FiscalDatabase] with the column adapters its schema needs, for either engine's driver.
 *
 * SQLDelight adds a table's adapter to the generated constructor only once a query reads or writes that
 * table, and a column carries its `AS` type (other than the native booleans) only from the work that first
 * queries it. Each repository adds its table's adapter here (`xxxAdapter = <val>`, decimals built from
 * [FiscalDecimalScales]) when its query file first uses the table. [create] passes the adapters of the
 * tables the query files use so far: tse_transaction, tse_signing_queue, tse_late_signing, tse_explanation,
 * tse_export_archive, kassenbuch_header, kassenbuch_line_item, cash_book, cash_book_close, employee_tip_payout (amount
 * and created_at; its two uuids stay TEXT, parsed by the repository), zbon (its timestamps and amounts; employee_id
 * stays TEXT, parsed by the repository) and the five Z-Bon summary tables tax_group, zbon_payment_summary,
 * zbon_promotion_summary, employee_zbon_summary and employee_zbon_payment_breakdown (their amounts and created_at;
 * employee_zbon_summary.employee_id stays TEXT, parsed by the repository), and the window columns of the bill, t_order
 * and cancellation stubs (SimulatedSignature.sq). zbon_stamm_terminals has no AS-typed column, so it needs no adapter.
 */
object FiscalDatabases {
    val tseTransaction =
        Tse_transaction.Adapter(
            start_timeAdapter = LocalDateTimeTextAdapter,
            end_timeAdapter = LocalDateTimeTextAdapter,
        )

    val tseSigningQueue =
        Tse_signing_queue.Adapter(
            created_atAdapter = LocalDateTimeTextAdapter,
            last_attempt_atAdapter = LocalDateTimeTextAdapter,
            signed_atAdapter = LocalDateTimeTextAdapter,
            next_retry_atAdapter = LocalDateTimeTextAdapter,
        )

    val tseLateSigning =
        Tse_late_signing.Adapter(
            queued_atAdapter = LocalDateTimeTextAdapter,
            signed_atAdapter = LocalDateTimeTextAdapter,
            abandoned_atAdapter = LocalDateTimeTextAdapter,
            failed_atAdapter = LocalDateTimeTextAdapter,
        )

    val tseExplanation = Tse_explanation.Adapter(created_atAdapter = LocalDateTimeTextAdapter)

    val tseExportArchive = Tse_export_archive.Adapter(created_atAdapter = LocalDateTimeTextAdapter)

    val kassenbuchHeader =
        Kassenbuch_header.Adapter(
            total_amountAdapter = decimal("kassenbuch_header", "total_amount"),
            current_balanceAdapter = decimal("kassenbuch_header", "current_balance"),
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val kassenbuchLineItem =
        Kassenbuch_line_item.Adapter(
            vorz_betragAdapter = decimal("kassenbuch_line_item", "vorz_betrag"),
            kostmengeAdapter = decimal("kassenbuch_line_item", "kostmenge"),
            skontoAdapter = decimal("kassenbuch_line_item", "skonto"),
            sub_balanceAdapter = decimal("kassenbuch_line_item", "sub_balance"),
        )

    val zbon =
        Zbon.Adapter(
            start_timeAdapter = LocalDateTimeTextAdapter,
            end_timeAdapter = LocalDateTimeTextAdapter,
            cancelled_amountAdapter = decimal("zbon", "cancelled_amount"),
            total_discountsAdapter = decimal("zbon", "total_discounts"),
            total_promotionsAdapter = decimal("zbon", "total_promotions"),
            total_pos_revenueAdapter = decimal("zbon", "total_pos_revenue"),
            total_receivable_clearedAdapter = decimal("zbon", "total_receivable_cleared"),
            admin_tip_revenueAdapter = decimal("zbon", "admin_tip_revenue"),
            opening_balanceAdapter = decimal("zbon", "opening_balance"),
            expensesAdapter = decimal("zbon", "expenses"),
            cash_revenueAdapter = decimal("zbon", "cash_revenue"),
            closing_balanceAdapter = decimal("zbon", "closing_balance"),
            created_atAdapter = LocalDateTimeTextAdapter,
            training_revenueAdapter = decimal("zbon", "training_revenue"),
            refund_amountAdapter = decimal("zbon", "refund_amount"),
            rebook_storno_amountAdapter = decimal("zbon", "rebook_storno_amount"),
            stamm_kasse_snapshot_atAdapter = LocalDateTimeTextAdapter,
        )

    val cashBook = Cash_book.Adapter(created_atAdapter = LocalDateTimeTextAdapter)

    val cashBookClose =
        Cash_book_close.Adapter(
            period_startAdapter = LocalDateTextAdapter,
            period_endAdapter = LocalDateTextAdapter,
            book_balanceAdapter = decimal("cash_book_close", "book_balance"),
            counted_balanceAdapter = decimal("cash_book_close", "counted_balance"),
            differenceAdapter = decimal("cash_book_close", "difference"),
            closed_atAdapter = LocalDateTimeTextAdapter,
        )

    val employeeTipPayout =
        Employee_tip_payout.Adapter(
            amountAdapter = decimal("employee_tip_payout", "amount"),
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val taxGroup =
        Tax_group.Adapter(
            net_amountAdapter = decimal("tax_group", "net_amount"),
            tax_amountAdapter = decimal("tax_group", "tax_amount"),
            gross_amountAdapter = decimal("tax_group", "gross_amount"),
        )

    val zbonPaymentSummary = Zbon_payment_summary.Adapter(amountAdapter = decimal("zbon_payment_summary", "amount"))

    val zbonPromotionSummary =
        Zbon_promotion_summary.Adapter(
            total_deductedAdapter = decimal("zbon_promotion_summary", "total_deducted"),
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val employeeZbonSummary =
        Employee_zbon_summary.Adapter(
            tipsAdapter = decimal("employee_zbon_summary", "tips"),
            total_revenueAdapter = decimal("employee_zbon_summary", "total_revenue"),
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val employeeZbonPaymentBreakdown =
        Employee_zbon_payment_breakdown.Adapter(amountAdapter = decimal("employee_zbon_payment_breakdown", "amount"))

    val bill = Bill.Adapter(end_timeAdapter = LocalDateTimeTextAdapter)

    val tOrder = T_order.Adapter(order_timeAdapter = LocalDateTimeTextAdapter)

    val cancellation = Cancellation.Adapter(created_atAdapter = LocalDateTimeTextAdapter)

    fun create(driver: SqlDriver): FiscalDatabase =
        FiscalDatabase(
            driver = driver,
            tse_transactionAdapter = tseTransaction,
            tse_signing_queueAdapter = tseSigningQueue,
            tse_late_signingAdapter = tseLateSigning,
            tse_explanationAdapter = tseExplanation,
            tse_export_archiveAdapter = tseExportArchive,
            kassenbuch_headerAdapter = kassenbuchHeader,
            kassenbuch_line_itemAdapter = kassenbuchLineItem,
            zbonAdapter = zbon,
            cash_bookAdapter = cashBook,
            cash_book_closeAdapter = cashBookClose,
            employee_tip_payoutAdapter = employeeTipPayout,
            tax_groupAdapter = taxGroup,
            zbon_payment_summaryAdapter = zbonPaymentSummary,
            zbon_promotion_summaryAdapter = zbonPromotionSummary,
            employee_zbon_summaryAdapter = employeeZbonSummary,
            employee_zbon_payment_breakdownAdapter = employeeZbonPaymentBreakdown,
            billAdapter = bill,
            t_orderAdapter = tOrder,
            cancellationAdapter = cancellation,
        )

    private fun decimal(
        table: String,
        column: String,
    ) = DecimalTextAdapter(FiscalDecimalScales.scaleOf(table, column))
}
