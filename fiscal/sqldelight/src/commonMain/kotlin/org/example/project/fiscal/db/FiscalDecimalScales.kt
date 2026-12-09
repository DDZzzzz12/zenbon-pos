package org.example.project.fiscal.db

/**
 * The scale of every decimal column of the fiscal tables, keyed `"table.column"`, equal to the scale of the
 * production `numeric` column. The SQLite schema stores decimals as TEXT, so the scale lives here, once: every store
 * builds its `DecimalTextAdapter` from [scaleOf], and the parity test derives its `decimal` SQLite families from the
 * keys. `FiscalDecimalScalesBaselineTest` proves every value equals the fresh-install baseline's scale, and that a table
 * listed here lists all its numeric columns.
 */
object FiscalDecimalScales {
    val ALL: Map<String, Int> =
        buildMap {
            fun scaled(
                scale: Int,
                table: String,
                vararg columns: String,
            ) = columns.forEach { put("$table.$it", scale) }

            // Scale 2: the Kassenbuch line amount (DECIMAL(12,2)) and its Skonto (DECIMAL(10,2)).
            scaled(2, "kassenbuch_line_item", "vorz_betrag", "skonto")

            // Scale 4: every other decimal — DECIMAL(19,4) money and kassenbuch_line_item.kostmenge (16,4).
            scaled(
                4,
                "zbon",
                "cancelled_amount",
                "total_discounts",
                "total_promotions",
                "total_pos_revenue",
                "total_receivable_cleared",
                "admin_tip_revenue",
                "opening_balance",
                "expenses",
                "cash_revenue",
                "closing_balance",
                "training_revenue",
                "refund_amount",
                "rebook_storno_amount",
            )
            scaled(4, "zbon_payment_summary", "amount")
            scaled(4, "zbon_promotion_summary", "total_deducted")
            scaled(4, "tax_group", "net_amount", "tax_amount", "gross_amount")
            scaled(4, "employee_zbon_summary", "tips", "total_revenue")
            scaled(4, "employee_zbon_payment_breakdown", "amount")
            scaled(4, "employee_tip_payout", "amount")
            scaled(4, "kassenbuch_header", "total_amount", "current_balance")
            scaled(4, "kassenbuch_line_item", "kostmenge", "sub_balance")
            scaled(4, "cash_book_close", "book_balance", "counted_balance", "difference")
        }

    /** The scale of [table].[column]; throws [IllegalArgumentException] for a column that is not a decimal here. */
    fun scaleOf(
        table: String,
        column: String,
    ): Int = requireNotNull(ALL["$table.$column"]) { "No fiscal decimal column $table.$column" }
}
