package org.example.project.testutils.seed.accounting

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.testutils.seed.uuid
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal

/**
 * Row access to the accounting tables on one TestDb engine (step 5 S4i): the TestDb twin of the H2 fixture objects
 * `InvoiceFixtures`, `StatementFixtures`, `PartyFixtures`, `SalesInvoiceFixtures` and `ContractFixtures`, table for
 * table. For rows no repository writes in the shape a test needs (decision D4): an invoice with chosen totals and no
 * document, a statement resolved by hand, a party role with chosen columns, a historic instalment. Each insert fills
 * the columns the old Exposed table objects defaulted client-side (`created_at` now, `normalized_name` "").
 */
class AccountingTables(
    engine: DatabaseEngine,
) {
    private val rows = AmbientRows(engine)
    private val stamped = { listOf<Pair<String, Any?>>("created_at" to currentTimeStamp()) }

    val invoices = DbRowTable(rows, "invoice", ::DbInvoice)
    val bookings = DbRowTable(rows, "invoice_booking", ::DbInvoiceBooking)
    val statements = DbRowTable(rows, "bank_statement", ::DbBankStatement)
    val transactions = DbRowTable(rows, "bank_statement_transaction", ::DbBankTransaction)
    val partners = DbRowTable(rows, "business_partner", ::DbPartner) { listOf("normalized_name" to "", "created_at" to currentTimeStamp()) }
    val suppliers = DbRowTable(rows, "supplier", ::DbSupplier, stamped)
    val debtors = DbRowTable(rows, "debtor", ::DbDebtor, stamped)
    val bankAccounts = DbRowTable(rows, "bank_account", ::DbBankAccount, stamped)
    val contracts = DbRowTable(rows, "contract", ::DbContract, stamped)
    val instalments = DbRowTable(rows, "contract_instalment", ::DbInstalment, stamped)
    val salesInvoices = DbRowTable(rows, "sales_invoice", ::DbSalesInvoice, stamped)

    init {
        listOf(invoices, bookings, statements, transactions, partners, suppliers, debtors, bankAccounts, contracts, instalments, salesInvoices)
            .forEach { it.owner = this }
    }

    /** One row of a table with no snapshot class here (`supplier_bank_account`, …), column by column; its id. */
    fun insertRow(
        table: String,
        vararg values: Pair<String, Any?>,
    ): Long = rows.insert(table, values.toList())

    /** The rows of [table] whose columns equal [where], by id, as column label → value. */
    fun rowsOf(
        table: String,
        vararg where: Pair<String, Any?>,
    ): List<Map<String, Any?>> = rows.select(table, where.toList())

    /** The lowest shop id (the old fixtures' `ShopInfo.all().first()`), read in the open transaction if there is one. */
    fun firstShopId(): Long = (rows.select("shop_info", orderBy = "shop_id").first().getValue("shop_id") as Number).toLong()

    /** The employee [username]'s id, read in the open transaction if there is one. */
    fun employeeId(username: String): java.util.UUID =
        rows.select("employees", listOf("username" to username), orderBy = "employee_id").single().uuid("employee_id")

    /**
     * An incoming invoice row with `LegacyDocumentFixtures.createInvoice`'s parameters and defaults (`created_at` now,
     * `updated_at` null), in the open transaction if there is one.
     */
    fun createInvoice(
        sourceDocumentId: Long? = null,
        eInvoiceFormat: String? = null,
        extractionSource: String = "MANUAL",
        invoiceNumber: String? = null,
        issueDate: LocalDateTime? = null,
        dueDate: LocalDateTime? = null,
        deliveryDate: LocalDateTime? = null,
        currency: String = "EUR",
        invoiceTypeCode: String = "380",
        precedingInvoiceReference: String? = null,
        buyerReference: String? = null,
        sellerName: String? = null,
        sellerVatId: String? = null,
        sellerTaxNumber: String? = null,
        sellerStreet: String? = null,
        sellerZip: String? = null,
        sellerCity: String? = null,
        sellerCountry: String? = null,
        sellerPhone: String? = null,
        sellerEmail: String? = null,
        paymentIban: String? = null,
        paymentReference: String? = null,
        paymentTermsText: String? = null,
        lineNetTotal: BigDecimal? = null,
        taxExclusiveTotal: BigDecimal? = null,
        taxTotal: BigDecimal? = null,
        taxInclusiveTotal: BigDecimal? = null,
        amountDue: BigDecimal? = null,
    ): DbInvoice =
        invoices.insert {
            this.sourceDocumentId = sourceDocumentId
            this.eInvoiceFormat = eInvoiceFormat
            this.extractionSource = extractionSource
            this.invoiceNumber = invoiceNumber
            this.issueDate = issueDate
            this.dueDate = dueDate
            this.deliveryDate = deliveryDate
            this.currency = currency
            this.invoiceTypeCode = invoiceTypeCode
            this.precedingInvoiceReference = precedingInvoiceReference
            this.buyerReference = buyerReference
            this.sellerName = sellerName
            this.sellerVatId = sellerVatId
            this.sellerTaxNumber = sellerTaxNumber
            this.sellerStreet = sellerStreet
            this.sellerZip = sellerZip
            this.sellerCity = sellerCity
            this.sellerCountry = sellerCountry
            this.sellerPhone = sellerPhone
            this.sellerEmail = sellerEmail
            this.paymentIban = paymentIban
            this.paymentReference = paymentReference
            this.paymentTermsText = paymentTermsText
            this.lineNetTotal = lineNetTotal
            this.taxExclusiveTotal = taxExclusiveTotal
            this.taxTotal = taxTotal
            this.taxInclusiveTotal = taxInclusiveTotal
            this.amountDue = amountDue
            this.createdAt = currentTimeStamp()
            this.updatedAt = null
        }
}
