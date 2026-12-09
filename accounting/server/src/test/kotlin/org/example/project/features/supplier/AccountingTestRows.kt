package org.example.project.features.supplier

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import java.util.UUID

/**
 * Raw inserts of the accounting rows the contract tests need but whose repositories are not on the engine
 * yet (`shop_info` stub, `sales_invoice`, `invoice` (also sourced from a document, with its Storno key and review stamp), `invoice_booking`, `payment_allocation`,
 * `debtor`, `documents` with its `employees` stub, a `business_partner` + `supplier` pair, the instalment's invoice link, `bank_statement`,
 * `document_links` and the two legacy metadata tables). Values are written as SQL literals — decimals as text
 * at the column scale (4, or 2 for the legacy metadata), timestamps through [LocalDateTimeTextAdapter.encode]
 * — so both engines coerce them to their column types. Run inside a write transaction; each insert returns
 * the new id.
 */
object AccountingTestRows {
    fun shop(
        engine: DatabaseEngine,
        shopId: Long = 1,
    ) {
        engine.driver.execute(null, "INSERT INTO shop_info (shop_id) VALUES ($shopId)", 0)
    }

    @Suppress("LongParameterList")
    fun invoice(
        engine: DatabaseEngine,
        supplierId: Long?,
        openAmount: String? = null,
        amountDue: String? = null,
        grossTotal: String? = null,
        createdAt: LocalDateTime = LocalDateTime.parse("2026-03-01T10:00:00"),
        invoiceNumber: String? = null,
        sourceDocumentId: Long? = null,
        extractionSource: String = "MANUAL",
        precedingInvoiceReference: String? = null,
        issueDate: LocalDateTime? = null,
        reviewedAt: LocalDateTime? = null,
        dueDate: LocalDateTime? = null,
        paymentReference: String? = null,
    ): Long =
        insert(
            engine,
            "INSERT INTO invoice (supplier_id, open_amount, amount_due, tax_inclusive_total, created_at, invoice_number, " +
                "source_document_id, extraction_source, preceding_invoice_reference, issue_date, reviewed_at, due_date, payment_reference) " +
                "VALUES (${supplierId ?: "NULL"}, ${decimal(openAmount)}, ${decimal(amountDue)}, ${decimal(grossTotal)}, ${timestamp(createdAt)}, " +
                "${text(invoiceNumber)}, ${sourceDocumentId ?: "NULL"}, ${text(extractionSource)}, ${text(precedingInvoiceReference)}, " +
                "${issueDate?.let(::timestamp) ?: "NULL"}, ${reviewedAt?.let(::timestamp) ?: "NULL"}, " +
                "${dueDate?.let(::timestamp) ?: "NULL"}, ${text(paymentReference)})",
        )

    fun booking(
        engine: DatabaseEngine,
        invoiceId: Long,
        paidAt: LocalDateTime?,
    ): Long = insert(engine, "INSERT INTO invoice_booking (invoice_id, paid_at) VALUES ($invoiceId, ${paidAt?.let(::timestamp) ?: "NULL"})")

    @Suppress("LongParameterList")
    fun allocation(
        engine: DatabaseEngine,
        invoiceId: Long?,
        amount: String,
        createdAt: LocalDateTime,
        targetKind: String = "INVOICE",
        contractInstalmentId: Long? = null,
        bankTransactionId: Long? = null,
        salesInvoiceId: Long? = null,
    ): Long =
        insert(
            engine,
            "INSERT INTO payment_allocation (source_kind, bank_transaction_id, target_kind, invoice_id, sales_invoice_id, " +
                "contract_instalment_id, amount, matched_by, created_at) " +
                "VALUES ('BANK', ${bankTransactionId ?: "NULL"}, '$targetKind', ${invoiceId ?: "NULL"}, ${salesInvoiceId ?: "NULL"}, " +
                "${contractInstalmentId ?: "NULL"}, ${decimal(amount)}, 'MANUAL', ${timestamp(createdAt)})",
        )

    /**
     * A `sales_invoice` with every NOT NULL column filled; returns its id. Needs the `shop_info` stub ([shop]).
     * [grossTotal] is the `tax_inclusive_total`; the service date is the issue date.
     */
    @Suppress("LongParameterList")
    fun salesInvoice(
        engine: DatabaseEngine,
        status: String = "ISSUED",
        openAmount: String? = null,
        amountDue: String? = null,
        grossTotal: String? = null,
        issueDate: LocalDateTime = LocalDateTime.parse("2026-03-01T00:00:00"),
        dueDate: LocalDateTime? = null,
        debtorId: Long? = null,
        shopId: Long = 1,
        buyerName: String = "Kunde GmbH",
        revenueOrigin: String = "STANDALONE",
        createdAt: LocalDateTime = LocalDateTime.parse("2026-03-01T10:00:00"),
        documentId: Long? = null,
    ): Long =
        insert(
            engine,
            "INSERT INTO sales_invoice (shop_id, status, revenue_origin, buyer_name, issue_date, service_date, due_date, " +
                "open_amount, amount_due, tax_inclusive_total, debtor_id, created_at, document_id) " +
                "VALUES ($shopId, ${text(status)}, ${text(revenueOrigin)}, ${text(buyerName)}, ${timestamp(issueDate)}, " +
                "${timestamp(issueDate)}, ${dueDate?.let(::timestamp) ?: "NULL"}, ${decimal(openAmount)}, ${decimal(amountDue)}, " +
                "${decimal(grossTotal)}, ${debtorId ?: "NULL"}, ${timestamp(createdAt)}, ${documentId ?: "NULL"})",
        )

    fun debtor(
        engine: DatabaseEngine,
        partnerId: Long,
        shopId: Long = 1,
        createdAt: LocalDateTime = LocalDateTime.parse("2026-03-01T10:00:00"),
    ): Long = insert(engine, "INSERT INTO debtor (shop_id, partner_id, created_at) VALUES ($shopId, $partnerId, ${timestamp(createdAt)})")

    /** A `business_partner` named [name] with its `supplier` (creditor role); returns the supplier id. */
    fun supplierWithParty(
        engine: DatabaseEngine,
        name: String,
        shopId: Long = 1,
        createdAt: LocalDateTime = LocalDateTime.parse("2026-03-01T10:00:00"),
    ): Long {
        val partnerId =
            insert(
                engine,
                "INSERT INTO business_partner (\"name\", shop_id, normalized_name, created_at) " +
                    "VALUES (${text(name)}, $shopId, ${text(name.lowercase())}, ${timestamp(createdAt)})",
            )
        return insert(engine, "INSERT INTO supplier (partner_id, created_at) VALUES ($partnerId, ${timestamp(createdAt)})")
    }

    /** A bare `business_partner` named [name]; returns its id. */
    fun party(
        engine: DatabaseEngine,
        name: String,
        shopId: Long = 1,
        createdAt: LocalDateTime = LocalDateTime.parse("2026-03-01T10:00:00"),
    ): Long =
        insert(
            engine,
            "INSERT INTO business_partner (\"name\", shop_id, normalized_name, created_at) " +
                "VALUES (${text(name)}, $shopId, ${text(name.lowercase())}, ${timestamp(createdAt)})",
        )

    /** A `supplier` (creditor role) of [partnerId], optionally recording [sepaCreditorId]; returns its id. */
    fun supplierOfParty(
        engine: DatabaseEngine,
        partnerId: Long,
        sepaCreditorId: String? = null,
        createdAt: LocalDateTime = LocalDateTime.parse("2026-03-01T10:00:00"),
    ): Long =
        insert(
            engine,
            "INSERT INTO supplier (partner_id, sepa_creditor_id, created_at) VALUES ($partnerId, ${text(sepaCreditorId)}, ${timestamp(createdAt)})",
        )

    /** A `supplier_bank_account` of [partnerId] holding [iban]; returns its id. */
    fun partyBankAccount(
        engine: DatabaseEngine,
        partnerId: Long,
        iban: String,
    ): Long = insert(engine, "INSERT INTO supplier_bank_account (partner_id, iban, verified) VALUES ($partnerId, ${text(iban)}, FALSE)")

    /** A `contract` with every NOT NULL column filled (monthly, due day 1); returns its id. Decimals as text at scale 4. */
    @Suppress("LongParameterList")
    fun contract(
        engine: DatabaseEngine,
        name: String,
        supplierId: Long? = null,
        isActive: Boolean = true,
        expectedAmount: String? = null,
        tolerancePct: String? = null,
        toleranceAbs: String? = null,
        sepaMandateId: String? = null,
        shopId: Long = 1,
    ): Long =
        insert(
            engine,
            "INSERT INTO contract (shop_id, supplier_id, \"name\", expected_amount, tolerance_pct, tolerance_abs, \"interval\", due_day, " +
                "start_date, sepa_mandate_id, is_active, created_at) " +
                "VALUES ($shopId, ${supplierId ?: "NULL"}, ${text(name)}, ${decimal(expectedAmount)}, ${decimal(tolerancePct)}, " +
                "${decimal(toleranceAbs)}, 'MONTHLY', 1, ${timestamp(LocalDateTime.parse("2026-01-01T00:00:00"))}, ${text(sepaMandateId)}, " +
                "${if (isActive) "TRUE" else "FALSE"}, ${timestamp(LocalDateTime.parse("2026-03-01T10:00:00"))})",
        )

    /** A `contract_instalment` of [contractId] due [dueDate]; returns its id. */
    fun instalment(
        engine: DatabaseEngine,
        contractId: Long,
        dueDate: LocalDateTime,
        expectedAmount: String? = null,
        openAmount: String? = null,
    ): Long =
        insert(
            engine,
            "INSERT INTO contract_instalment (contract_id, due_date, expected_amount, open_amount, created_at) " +
                "VALUES ($contractId, ${timestamp(dueDate)}, ${decimal(expectedAmount)}, ${decimal(openAmount)}, " +
                "${timestamp(LocalDateTime.parse("2026-03-01T10:00:00"))})",
        )

    /** A key-only row of one of the ecr stubs (`bill`, `t_order_item`, `bill_promotion`); returns its id. */
    fun keyStub(
        engine: DatabaseEngine,
        table: String,
    ): Long {
        require(table in KEY_STUBS) { "Not a key-only stub: $table" }
        return insert(engine, "INSERT INTO $table DEFAULT VALUES")
    }

    private val KEY_STUBS = setOf("bill", "t_order_item", "bill_promotion")

    /** An `employees` stub row keyed [uuid]. */
    fun employee(
        engine: DatabaseEngine,
        uuid: UUID,
    ) {
        engine.driver.execute(null, "INSERT INTO employees (employee_id) VALUES ('$uuid')", 0)
    }

    /**
     * A `documents` row with every NOT NULL column filled; returns its id. Without [uploadedBy] it is uploaded
     * by a fresh `employees` stub; with it, that employee must exist ([employee]). [contentHash] defaults to a
     * value unique to the row, and the file path is always unique.
     */
    @Suppress("LongParameterList")
    fun document(
        engine: DatabaseEngine,
        filename: String = "contract.pdf",
        uploadedAt: LocalDateTime = LocalDateTime.parse("2026-03-01T10:00:00"),
        fileType: String = "pdf",
        isActive: Boolean = true,
        contentHash: String? = null,
        uploadedBy: UUID? = null,
        fileSize: Long = 1024,
        ocrText: String? = null,
    ): Long {
        val uploader = uploadedBy ?: UUID.randomUUID().also { employee(engine, it) }
        val unique = UUID.randomUUID().toString()
        return insert(
            engine,
            "INSERT INTO documents (filename, file_type, file_path, file_size, uploaded_at, uploaded_by, content_hash, is_active, ocr_text) " +
                "VALUES (${text(filename)}, ${text(fileType)}, ${text("/documents/$unique/$filename")}, $fileSize, ${timestamp(uploadedAt)}, " +
                "'$uploader', ${text(contentHash ?: "hash-$unique")}, ${if (isActive) "TRUE" else "FALSE"}, ${text(ocrText)})",
        )
    }

    /** A normalized `invoice` sourced from [sourceDocumentId]; returns its id. [grossTotal] is the `tax_inclusive_total`. */
    @Suppress("LongParameterList")
    fun documentInvoice(
        engine: DatabaseEngine,
        sourceDocumentId: Long,
        sellerName: String? = null,
        invoiceNumber: String? = null,
        issueDate: LocalDateTime? = null,
        grossTotal: String? = null,
    ): Long =
        insert(
            engine,
            "INSERT INTO invoice (source_document_id, seller_name, invoice_number, issue_date, tax_inclusive_total, created_at) " +
                "VALUES ($sourceDocumentId, ${text(sellerName)}, ${text(invoiceNumber)}, ${issueDate?.let(::timestamp) ?: "NULL"}, " +
                "${decimal(grossTotal)}, ${timestamp(LocalDateTime.parse("2026-03-01T10:00:00"))})",
        )

    /** A normalized `bank_statement` sourced from [sourceDocumentId]; returns its id. */
    fun bankStatement(
        engine: DatabaseEngine,
        sourceDocumentId: Long,
        statementDate: LocalDateTime?,
    ): Long =
        insert(
            engine,
            "INSERT INTO bank_statement (source_document_id, statement_date, created_at) " +
                "VALUES ($sourceDocumentId, ${statementDate?.let(::timestamp) ?: "NULL"}, ${timestamp(LocalDateTime.parse("2026-03-01T10:00:00"))})",
        )

    /**
     * A frozen `document_invoice_metadata` row for [documentId]; returns its id. Test-only: no main code writes
     * the table. [gross] is text at the column scale (2).
     */
    fun legacyInvoiceMetadata(
        engine: DatabaseEngine,
        documentId: Long,
        invoiceDate: LocalDateTime?,
        gross: String?,
        vendor: String?,
    ): Long =
        insert(
            engine,
            "INSERT INTO document_invoice_metadata (pdf_document_id, invoice_date, gross_amount, vendor_name) " +
                "VALUES ($documentId, ${invoiceDate?.let(::timestamp) ?: "NULL"}, ${decimal(gross, 2)}, ${text(vendor)})",
        )

    /** A `document_bank_statement_metadata` row for [documentId]; returns its id. [closingBalance] at scale 2. */
    @Suppress("LongParameterList")
    fun legacyBankMetadata(
        engine: DatabaseEngine,
        documentId: Long,
        bankName: String?,
        statementNumber: String?,
        statementDate: LocalDateTime?,
        closingBalance: String?,
    ): Long =
        insert(
            engine,
            "INSERT INTO document_bank_statement_metadata (pdf_document_id, bank_name, statement_number, statement_date, closing_balance) " +
                "VALUES ($documentId, ${text(bankName)}, ${text(statementNumber)}, ${statementDate?.let(::timestamp) ?: "NULL"}, " +
                "${decimal(closingBalance, 2)})",
        )

    /** A `document_links` row from [documentId] to [statementId]; returns its id. */
    fun link(
        engine: DatabaseEngine,
        documentId: Long,
        statementId: Long,
    ): Long =
        insert(
            engine,
            "INSERT INTO document_links (document_id, bank_statement_document_id, linked_by, linked_at) " +
                "VALUES ($documentId, $statementId, ${text(UUID.randomUUID().toString())}, ${timestamp(LocalDateTime.parse("2026-03-01T10:00:00"))})",
        )

    /** A `bank_account` of the shop with [iban]; returns its id. */
    fun bankAccount(
        engine: DatabaseEngine,
        iban: String,
        shopId: Long = 1,
    ): Long =
        insert(
            engine,
            "INSERT INTO bank_account (shop_id, iban, created_at) VALUES ($shopId, ${text(iban)}, ${timestamp(LocalDateTime.parse("2026-03-01T10:00:00"))})",
        )

    /** Assigns [statementId] to our own [bankAccountId] (the statement is then "resolved"). */
    fun assignStatement(
        engine: DatabaseEngine,
        statementId: Long,
        bankAccountId: Long,
    ) {
        engine.driver.execute(null, "UPDATE bank_statement SET bank_account_id = $bankAccountId WHERE id = $statementId", 0)
    }

    /** A credit `bank_statement_transaction` on [statementId] valued [valueDate]; returns its id. Decimals at scale 4. */
    @Suppress("LongParameterList")
    fun bankTransaction(
        engine: DatabaseEngine,
        statementId: Long,
        amount: String,
        valueDate: LocalDateTime = LocalDateTime.parse("2026-03-10T00:00:00"),
        openAmount: String? = null,
        reversal: Boolean = false,
        duplicateOf: Long? = null,
        creditDebit: String = "CRDT",
        endToEndId: String? = null,
    ): Long =
        insert(
            engine,
            "INSERT INTO bank_statement_transaction (statement_id, booking_date, value_date, amount, credit_debit, open_amount, " +
                "reversal_indicator, duplicate_of_transaction_id, end_to_end_id) " +
                "VALUES ($statementId, ${timestamp(valueDate)}, ${timestamp(valueDate)}, ${decimal(amount)}, ${text(creditDebit)}, " +
                "${decimal(openAmount)}, ${if (reversal) "TRUE" else "FALSE"}, ${duplicateOf ?: "NULL"}, ${text(endToEndId)})",
        )

    /** A key-only `kassenbuch_header` stub row (the fiscal source of a cash-book allocation); returns its id. */
    fun kassenbuchHeader(engine: DatabaseEngine): Long = insert(engine, "INSERT INTO kassenbuch_header DEFAULT VALUES")

    /** Links an instalment to an invoice. Test-only: no main code writes `contract_instalment.invoice_id`. */
    fun linkInstalmentInvoice(
        engine: DatabaseEngine,
        instalmentId: Long,
        invoiceId: Long,
    ) {
        engine.driver.execute(null, "UPDATE contract_instalment SET invoice_id = $invoiceId WHERE id = $instalmentId", 0)
    }

    private fun insert(
        engine: DatabaseEngine,
        sql: String,
    ): Long {
        engine.driver.execute(null, sql, 0)
        return engine.sql.lastInsertId()
    }

    /** Text at [scale] (4 unless the column says otherwise), as the column stores it; NULL for null. */
    private fun decimal(
        value: String?,
        scale: Int = 4,
    ): String = value?.let { "'${java.math.BigDecimal(it).setScale(scale).toPlainString()}'" } ?: "NULL"

    private fun text(value: String?): String = value?.let { "'${it.replace("'", "''")}'" } ?: "NULL"

    private fun timestamp(value: LocalDateTime): String = "'${LocalDateTimeTextAdapter.encode(value)}'"
}
