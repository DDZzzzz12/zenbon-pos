package org.example.project.accounting.db

import app.cash.sqldelight.db.SqlDriver
import org.example.project.db.adapters.DecimalTextAdapter
import org.example.project.db.adapters.InstantTextAdapter
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.db.adapters.UuidTextAdapter

/**
 * Builds an [AccountingDatabase] with the column adapters its schema needs, for either engine's driver.
 *
 * SQLDelight adds a table's adapter to the generated constructor only once a query reads or writes that
 * table. Each store adds its table's adapter here (`xxxAdapter = <val>`, decimals built from
 * [AccountingDecimalScales]) when its query file first uses the table. [create] passes the adapters of the
 * tables the query files use so far (datev_export_log, issue_report_settings, bank_account,
 * business_partner, supplier, debtor, contract, contract_instalment, documents, document_links,
 * document_invoice_metadata (read only: the table is frozen), document_bank_statement_metadata, the
 * employees stub of the uploader check, the incoming-invoice aggregate (invoice, invoice_line,
 * invoice_vat_breakdown, invoice_allowance_charge, invoice_booking) and the payment_allocation reads of the
 * supplier aggregates, the contracts and the reversal sweep, the bank-statement aggregate
 * (bank_statement, bank_statement_transaction) and the outgoing-invoice aggregate (sales_invoice, sales_invoice_line,
 * sales_invoice_vat_breakdown, sales_invoice_allowance_charge, sales_invoice_booking); supplier_bank_account has no adapted column; debtor's
 * einvoice_format stays plain text, mapped to its enum by the repository).
 */
object AccountingDatabases {
    val datevExportLog =
        Datev_export_log.Adapter(
            period_startAdapter = LocalDateTimeTextAdapter,
            period_endAdapter = LocalDateTimeTextAdapter,
            exported_atAdapter = LocalDateTimeTextAdapter,
            exported_by_user_idAdapter = UuidTextAdapter,
        )

    val issueReportSettings =
        Issue_report_settings.Adapter(
            token_set_atAdapter = InstantTextAdapter,
            updated_atAdapter = InstantTextAdapter,
        )

    val bankAccount =
        Bank_account.Adapter(
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val businessPartner =
        Business_partner.Adapter(
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val supplier =
        Supplier.Adapter(
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val debtor =
        Debtor.Adapter(
            customer_idAdapter = UuidTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val invoice =
        Invoice.Adapter(
            issue_dateAdapter = LocalDateTimeTextAdapter,
            due_dateAdapter = LocalDateTimeTextAdapter,
            delivery_dateAdapter = LocalDateTimeTextAdapter,
            line_net_totalAdapter = decimal("invoice", "line_net_total"),
            tax_exclusive_totalAdapter = decimal("invoice", "tax_exclusive_total"),
            tax_totalAdapter = decimal("invoice", "tax_total"),
            tax_inclusive_totalAdapter = decimal("invoice", "tax_inclusive_total"),
            amount_dueAdapter = decimal("invoice", "amount_due"),
            open_amountAdapter = decimal("invoice", "open_amount"),
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
            reviewed_atAdapter = LocalDateTimeTextAdapter,
        )

    val invoiceLine =
        Invoice_line.Adapter(
            quantityAdapter = decimal("invoice_line", "quantity"),
            net_unit_priceAdapter = decimal("invoice_line", "net_unit_price"),
            line_net_amountAdapter = decimal("invoice_line", "line_net_amount"),
            vat_rateAdapter = decimal("invoice_line", "vat_rate"),
        )

    val invoiceVatBreakdown =
        Invoice_vat_breakdown.Adapter(
            vat_rateAdapter = decimal("invoice_vat_breakdown", "vat_rate"),
            taxable_amountAdapter = decimal("invoice_vat_breakdown", "taxable_amount"),
            vat_amountAdapter = decimal("invoice_vat_breakdown", "vat_amount"),
        )

    val invoiceAllowanceCharge =
        Invoice_allowance_charge.Adapter(
            amountAdapter = decimal("invoice_allowance_charge", "amount"),
            base_amountAdapter = decimal("invoice_allowance_charge", "base_amount"),
            percentageAdapter = decimal("invoice_allowance_charge", "percentage"),
            vat_rateAdapter = decimal("invoice_allowance_charge", "vat_rate"),
        )

    val invoiceBooking =
        Invoice_booking.Adapter(
            cost_amountAdapter = decimal("invoice_booking", "cost_amount"),
            paid_atAdapter = LocalDateTimeTextAdapter,
        )

    val paymentAllocation =
        Payment_allocation.Adapter(
            amountAdapter = decimal("payment_allocation", "amount"),
            confidenceAdapter = decimal("payment_allocation", "confidence"),
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val contract =
        Contract.Adapter(
            expected_amountAdapter = decimal("contract", "expected_amount"),
            tolerance_pctAdapter = decimal("contract", "tolerance_pct"),
            tolerance_absAdapter = decimal("contract", "tolerance_abs"),
            start_dateAdapter = LocalDateTimeTextAdapter,
            end_dateAdapter = LocalDateTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val contractInstalment =
        Contract_instalment.Adapter(
            due_dateAdapter = LocalDateTimeTextAdapter,
            expected_amountAdapter = decimal("contract_instalment", "expected_amount"),
            open_amountAdapter = decimal("contract_instalment", "open_amount"),
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val documents =
        Documents.Adapter(
            uploaded_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
            uploaded_byAdapter = UuidTextAdapter,
        )

    val documentLinks =
        Document_links.Adapter(
            linked_atAdapter = LocalDateTimeTextAdapter,
        )

    val documentInvoiceMetadata =
        Document_invoice_metadata.Adapter(
            invoice_dateAdapter = LocalDateTimeTextAdapter,
            due_dateAdapter = LocalDateTimeTextAdapter,
            net_amountAdapter = decimal("document_invoice_metadata", "net_amount"),
            gross_amountAdapter = decimal("document_invoice_metadata", "gross_amount"),
            tax_amountAdapter = decimal("document_invoice_metadata", "tax_amount"),
            tax_rateAdapter = decimal("document_invoice_metadata", "tax_rate"),
            delivery_dateAdapter = LocalDateTimeTextAdapter,
            paid_atAdapter = LocalDateTimeTextAdapter,
            cost_amountAdapter = decimal("document_invoice_metadata", "cost_amount"),
            exchange_rateAdapter = decimal("document_invoice_metadata", "exchange_rate"),
            eu_tax_rateAdapter = decimal("document_invoice_metadata", "eu_tax_rate"),
            delivery_date_startAdapter = LocalDateTimeTextAdapter,
            delivery_date_endAdapter = LocalDateTimeTextAdapter,
        )

    val documentBankStatementMetadata =
        Document_bank_statement_metadata.Adapter(
            statement_dateAdapter = LocalDateTimeTextAdapter,
            period_startAdapter = LocalDateTimeTextAdapter,
            period_endAdapter = LocalDateTimeTextAdapter,
            opening_balanceAdapter = decimal("document_bank_statement_metadata", "opening_balance"),
            closing_balanceAdapter = decimal("document_bank_statement_metadata", "closing_balance"),
        )

    val bankStatement =
        Bank_statement.Adapter(
            statement_dateAdapter = LocalDateTimeTextAdapter,
            period_startAdapter = LocalDateTimeTextAdapter,
            period_endAdapter = LocalDateTimeTextAdapter,
            opening_balanceAdapter = decimal("bank_statement", "opening_balance"),
            closing_balanceAdapter = decimal("bank_statement", "closing_balance"),
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val bankStatementTransaction =
        Bank_statement_transaction.Adapter(
            booking_dateAdapter = LocalDateTimeTextAdapter,
            value_dateAdapter = LocalDateTimeTextAdapter,
            amountAdapter = decimal("bank_statement_transaction", "amount"),
            reversal_processed_atAdapter = LocalDateTimeTextAdapter,
            open_amountAdapter = decimal("bank_statement_transaction", "open_amount"),
        )

    val salesInvoice =
        Sales_invoice.Adapter(
            issue_dateAdapter = LocalDateTimeTextAdapter,
            service_dateAdapter = LocalDateTimeTextAdapter,
            due_dateAdapter = LocalDateTimeTextAdapter,
            line_net_totalAdapter = decimal("sales_invoice", "line_net_total"),
            allowance_totalAdapter = decimal("sales_invoice", "allowance_total"),
            charge_totalAdapter = decimal("sales_invoice", "charge_total"),
            tax_exclusive_totalAdapter = decimal("sales_invoice", "tax_exclusive_total"),
            tax_totalAdapter = decimal("sales_invoice", "tax_total"),
            tax_inclusive_totalAdapter = decimal("sales_invoice", "tax_inclusive_total"),
            prepaid_amountAdapter = decimal("sales_invoice", "prepaid_amount"),
            amount_dueAdapter = decimal("sales_invoice", "amount_due"),
            open_amountAdapter = decimal("sales_invoice", "open_amount"),
            tse_start_timeAdapter = LocalDateTimeTextAdapter,
            tse_end_timeAdapter = LocalDateTimeTextAdapter,
            issued_atAdapter = LocalDateTimeTextAdapter,
            issued_byAdapter = UuidTextAdapter,
            cancelled_atAdapter = LocalDateTimeTextAdapter,
            cancelled_byAdapter = UuidTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val salesInvoiceLine =
        Sales_invoice_line.Adapter(
            quantityAdapter = decimal("sales_invoice_line", "quantity"),
            net_unit_priceAdapter = decimal("sales_invoice_line", "net_unit_price"),
            line_net_amountAdapter = decimal("sales_invoice_line", "line_net_amount"),
            vat_rateAdapter = decimal("sales_invoice_line", "vat_rate"),
            vat_amountAdapter = decimal("sales_invoice_line", "vat_amount"),
            line_gross_amountAdapter = decimal("sales_invoice_line", "line_gross_amount"),
            gross_unit_priceAdapter = decimal("sales_invoice_line", "gross_unit_price"),
        )

    val salesInvoiceVatBreakdown =
        Sales_invoice_vat_breakdown.Adapter(
            vat_rateAdapter = decimal("sales_invoice_vat_breakdown", "vat_rate"),
            taxable_amountAdapter = decimal("sales_invoice_vat_breakdown", "taxable_amount"),
            vat_amountAdapter = decimal("sales_invoice_vat_breakdown", "vat_amount"),
        )

    val salesInvoiceAllowanceCharge =
        Sales_invoice_allowance_charge.Adapter(
            amountAdapter = decimal("sales_invoice_allowance_charge", "amount"),
            base_amountAdapter = decimal("sales_invoice_allowance_charge", "base_amount"),
            percentageAdapter = decimal("sales_invoice_allowance_charge", "percentage"),
            vat_rateAdapter = decimal("sales_invoice_allowance_charge", "vat_rate"),
            vat_amountAdapter = decimal("sales_invoice_allowance_charge", "vat_amount"),
            gross_amountAdapter = decimal("sales_invoice_allowance_charge", "gross_amount"),
        )

    val salesInvoiceBooking =
        Sales_invoice_booking.Adapter(
            posted_atAdapter = LocalDateTimeTextAdapter,
        )

    val employees =
        Employees.Adapter(
            employee_idAdapter = UuidTextAdapter,
        )

    private fun decimal(
        table: String,
        column: String,
    ) = DecimalTextAdapter(AccountingDecimalScales.scaleOf(table, column))

    fun create(driver: SqlDriver): AccountingDatabase =
        AccountingDatabase(
            driver = driver,
            datev_export_logAdapter = datevExportLog,
            issue_report_settingsAdapter = issueReportSettings,
            bank_accountAdapter = bankAccount,
            business_partnerAdapter = businessPartner,
            supplierAdapter = supplier,
            debtorAdapter = debtor,
            invoiceAdapter = invoice,
            invoice_lineAdapter = invoiceLine,
            invoice_vat_breakdownAdapter = invoiceVatBreakdown,
            invoice_allowance_chargeAdapter = invoiceAllowanceCharge,
            invoice_bookingAdapter = invoiceBooking,
            payment_allocationAdapter = paymentAllocation,
            contractAdapter = contract,
            contract_instalmentAdapter = contractInstalment,
            documentsAdapter = documents,
            document_linksAdapter = documentLinks,
            document_invoice_metadataAdapter = documentInvoiceMetadata,
            document_bank_statement_metadataAdapter = documentBankStatementMetadata,
            employeesAdapter = employees,
            bank_statementAdapter = bankStatement,
            bank_statement_transactionAdapter = bankStatementTransaction,
            sales_invoiceAdapter = salesInvoice,
            sales_invoice_lineAdapter = salesInvoiceLine,
            sales_invoice_vat_breakdownAdapter = salesInvoiceVatBreakdown,
            sales_invoice_allowance_chargeAdapter = salesInvoiceAllowanceCharge,
            sales_invoice_bookingAdapter = salesInvoiceBooking,
        )
}
