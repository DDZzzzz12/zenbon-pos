package org.example.project.accounting.db

/**
 * The scale of every decimal column of the accounting tables, keyed `"table.column"`, equal to the scale of the
 * production `numeric` column. The SQLite schema stores decimals as TEXT, so the scale lives here, once: every store
 * builds its `DecimalTextAdapter` from [scaleOf], and the parity test derives its `decimal` SQLite families from the
 * keys. `AccountingDecimalScalesBaselineTest` proves every value equals the fresh-install baseline's scale, and that a table
 * listed here lists all its numeric columns.
 */
object AccountingDecimalScales {
    val ALL: Map<String, Int> =
        buildMap {
            fun scaled(
                scale: Int,
                table: String,
                vararg columns: String,
            ) = columns.forEach { put("$table.$it", scale) }

            // Scale 2: the legacy metadata amounts, and every VAT rate and percentage (DECIMAL(5,2)).
            scaled(2, "document_invoice_metadata", "net_amount", "gross_amount", "tax_amount", "tax_rate", "cost_amount", "eu_tax_rate")
            scaled(2, "document_bank_statement_metadata", "opening_balance", "closing_balance")
            scaled(2, "invoice_line", "vat_rate")
            scaled(2, "invoice_vat_breakdown", "vat_rate")
            scaled(2, "invoice_allowance_charge", "percentage", "vat_rate")
            scaled(2, "sales_invoice_line", "vat_rate")
            scaled(2, "sales_invoice_vat_breakdown", "vat_rate")
            scaled(2, "sales_invoice_allowance_charge", "percentage", "vat_rate")

            // Scale 6: the legacy exchange rate (DECIMAL(18,6)).
            scaled(6, "document_invoice_metadata", "exchange_rate")

            // Scale 4: every other decimal — DECIMAL(19,4) money, contract.tolerance_pct (9,4) and
            // payment_allocation.confidence (5,4).
            scaled(4, "contract", "expected_amount", "tolerance_pct", "tolerance_abs")
            scaled(4, "invoice", "line_net_total", "tax_exclusive_total", "tax_total", "tax_inclusive_total", "amount_due", "open_amount")
            scaled(4, "invoice_line", "quantity", "net_unit_price", "line_net_amount")
            scaled(4, "invoice_vat_breakdown", "taxable_amount", "vat_amount")
            scaled(4, "invoice_allowance_charge", "amount", "base_amount")
            scaled(4, "invoice_booking", "cost_amount")
            scaled(4, "contract_instalment", "expected_amount", "open_amount")
            scaled(4, "bank_statement", "opening_balance", "closing_balance")
            scaled(4, "bank_statement_transaction", "amount", "open_amount")
            scaled(
                4,
                "sales_invoice",
                "line_net_total",
                "allowance_total",
                "charge_total",
                "tax_exclusive_total",
                "tax_total",
                "tax_inclusive_total",
                "prepaid_amount",
                "amount_due",
                "open_amount",
            )
            scaled(4, "sales_invoice_line", "quantity", "net_unit_price", "line_net_amount", "vat_amount", "line_gross_amount", "gross_unit_price")
            scaled(4, "sales_invoice_vat_breakdown", "taxable_amount", "vat_amount")
            scaled(4, "sales_invoice_allowance_charge", "amount", "base_amount", "vat_amount", "gross_amount")
            scaled(4, "payment_allocation", "amount", "confidence")
        }

    /** The scale of [table].[column]; throws [IllegalArgumentException] for a column that is not a decimal here. */
    fun scaleOf(
        table: String,
        column: String,
    ): Int = requireNotNull(ALL["$table.$column"]) { "No accounting decimal column $table.$column" }
}
