package org.example.project.features.customexport

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.customexport.CustomExportDto
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.database.PostgresBaseline
import org.example.project.db.DatabaseEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.SchemaSnapshot
import org.example.project.db.testing.TableShape
import org.example.project.features.customexport.ExportFixtures.Companion.ts
import org.example.project.features.customexport.ExportFixtures.Companion.uuid
import org.example.project.features.customexport.data.repository.ExportDefinitionRepositoryImpl
import org.example.project.features.customexport.data.repository.ExportQueryRepository
import org.example.project.features.customexport.data.service.CustomExportServiceImpl
import org.example.project.features.customexport.domain.catalogue.ExportTableRegistry
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The custom-export runner on a real engine: [CustomExportServiceImpl] with its production
 * collaborators — [ExportDefinitionRepositoryImpl], [ExportQueryRepository] and the engine's
 * transactor — over fixture rows in the production table shapes.
 *
 * Every case asserts **one CSV literal**, and both legs ([ExportRunnerPostgresTest],
 * [ExportRunnerSqliteTest]) assert the same one. A case that passes on one engine and fails on the
 * other is an engine difference in the runner, never a reason to give the legs different expectations.
 *
 * Rows come out in the runner's own order — the subject's date column, NULL last, then the root id —
 * so each literal pins the row order too. "RF n" in a case's KDoc names the Part 2 Review Focus item it
 * pins.
 */
abstract class ExportRunnerContract {
    /** A fresh engine over an empty production-shaped schema with the backoffice tables beside it. */
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var fixtures: ExportFixtures

    @BeforeEach
    fun setUpRunner() {
        engine = newEngine()
        fixtures = ExportFixtures(engine, productionTables)
    }

    @AfterEach
    fun closeRunner() {
        engine.close()
        afterEngineClosed()
    }

    /** Fixture rows, written in one write transaction. */
    protected fun seed(block: ExportFixtures.() -> Unit) = runBlocking { engine.transactor.run(write = true) { fixtures.block() } }

    /**
     * Saves a definition of [subject] with [fields] (field key to heading, in column order) and runs it,
     * holding every capability: what is asserted here is the file, not the access rules.
     */
    protected fun export(
        subject: String,
        fields: List<Pair<String, String>>,
        toggles: List<String> = emptyList(),
        dateFrom: String? = null,
        dateTo: String? = null,
        rowCap: Int = CustomExportServiceImpl.DEFAULT_ROW_CAP,
    ): CustomExportDto.RunResultDto {
        val service =
            CustomExportServiceImpl(
                tx = engine.transactor,
                definitions = ExportDefinitionRepositoryImpl(engine),
                shops = ShopOne,
                queries = ExportQueryRepository(engine),
                engineKind = engine.kind,
                rowCap = rowCap,
            )
        val request =
            CustomExportDto.SaveDefinitionRequestDto(
                name = "Vertrag",
                subjectKey = subject,
                fields = fields.mapIndexed { index, (key, heading) -> CustomExportDto.DefinitionFieldDto(key, index, heading) },
                dateFrom = dateFrom,
                dateTo = dateTo,
                enabledToggles = toggles,
            )
        return runBlocking {
            val saved = service.save(request, HELD, "admin")
            service.run(saved.id, HELD)
        }
    }

    /** The file as text: BOM checked and dropped, CRLF as `\n`, without the final line end. */
    protected fun CustomExportDto.RunResultDto.csv(): String {
        assertTrue(bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte(), "UTF-8 BOM")
        return bytes
            .copyOfRange(3, bytes.size)
            .toString(Charsets.UTF_8)
            .replace("\r\n", "\n")
            .removeSuffix("\n")
    }

    // ---- One run per subject, each with at least one relation column where the subject has one ----

    @Test
    fun `partner - one row per partner with a to-one role column and a two-hop customer name`() {
        seed {
            partner(1, "Alpha GmbH")
            supplier(10, 1, creditorNo = "K-100")
            customer(uuid(1), "C-1", "Berger")
            debtor(20, 1, customerId = uuid(1))
            partner(2, "Beta AG", createdAt = ts("2026-09-02T08:00"))
        }
        val result =
            export(
                "partner",
                listOf(
                    "partner.name" to "Name",
                    "supplier:by:partner_id.creditor_no" to "Kreditor",
                    "debtor:by:partner_id.customers:via:customer_id.last_name" to "Kunde",
                ),
            )
        assertEquals(
            """
            Name;Kreditor;Kunde
            Alpha GmbH;K-100;Berger
            Beta AG;;
            """.trimIndent(),
            result.csv(),
        )
    }

    @Test
    fun `invoice - incoming invoices with supplier name over two hops and the booking's payment date`() {
        seed {
            partner(1, "Lieferant Eins")
            supplier(10, 1, creditorNo = "K-1")
            invoice(100, "ER-1", supplierId = 10, issueDate = ts("2026-09-10T00:00"), total = "119.00")
            invoiceBooking(200, 100, paidAt = ts("2026-09-20T09:30"))
            invoice(101, "ER-2", supplierId = 10, issueDate = ts("2026-09-11T00:00"), total = "-5.5000")
        }
        val result =
            export(
                "invoice",
                listOf(
                    "invoice.invoice_number" to "Nummer",
                    "invoice.issue_date" to "Datum",
                    "invoice.tax_inclusive_total" to "Brutto",
                    "supplier:via:supplier_id.business_partner:via:partner_id.name" to "Lieferant",
                    "invoice_booking:by:invoice_id.paid_at" to "Bezahlt",
                ),
            )
        assertEquals(
            """
            Nummer;Datum;Brutto;Lieferant;Bezahlt
            ER-1;2026-09-10;119,00;Lieferant Eins;2026-09-20
            ER-2;2026-09-11;-5,50;Lieferant Eins;
            """.trimIndent(),
            result.csv(),
        )
    }

    @Test
    fun `sales_invoice - outgoing invoices with the debtor's partner name and the bill it settles`() {
        seed {
            partner(1, "Kunde AG")
            debtor(20, 1)
            bill(300, "B-1")
            salesInvoice(400, "AR-1", issueDate = ts("2026-09-10T00:00"), total = "238.00", debtorId = 20, billId = 300)
            salesInvoice(401, "AR-2", issueDate = ts("2026-09-11T00:00"), status = "DRAFT", total = "10.00")
        }
        val result =
            export(
                "sales_invoice",
                listOf(
                    "sales_invoice.invoice_number" to "Nummer",
                    "sales_invoice.status" to "Status",
                    "sales_invoice.tax_inclusive_total" to "Brutto",
                    "debtor:via:debtor_id.business_partner:via:partner_id.name" to "Kunde",
                    "bill:via:bill_id.bill_number" to "Beleg",
                ),
            )
        assertEquals(
            """
            Nummer;Status;Brutto;Kunde;Beleg
            AR-1;ISSUED;238,00;Kunde AG;B-1
            AR-2;DRAFT;10,00;;
            """.trimIndent(),
            result.csv(),
        )
    }

    @Test
    fun `produkt - the article list with its category by name and the price at scale 2`() {
        seed {
            category(1, "Speisen")
            category(2, "Getränke")
            product(10, "ART-1", "Wiener Schnitzel", "23.8000", categoryId = 1)
            product(11, "ART-2", "Apfelschorle", "4.5", categoryId = 2)
        }
        val result =
            export(
                "produkt",
                listOf(
                    "produkt.product_number" to "Artikelnummer",
                    "produkt.name" to "Bezeichnung",
                    "produkt.price" to "Preis",
                    "product_category:via:category_id.name" to "Warengruppe",
                ),
            )
        assertEquals(
            """
            Artikelnummer;Bezeichnung;Preis;Warengruppe
            ART-1;Wiener Schnitzel;23,80;Speisen
            ART-2;Apfelschorle;4,50;Getränke
            """.trimIndent(),
            result.csv(),
        )
    }

    /** Also the "COUNT of no related rows is 0, SUM of none is blank" case for a root-anchored path. */
    @Test
    fun `kunde - one row per customer with the outgoing-invoice count and revenue`() {
        seed {
            customer(uuid(1), "K-1", "Berger")
            customer(uuid(2), "K-2", "Claus", createdAt = ts("2026-09-02T08:00"))
            partner(1, "Berger GmbH")
            debtor(20, 1, customerId = uuid(1))
            salesInvoice(400, "AR-1", total = "100.00", debtorId = 20)
            salesInvoice(401, "AR-2", total = "20.50", debtorId = 20)
        }
        val result =
            export(
                "kunde",
                listOf(
                    "kunde.customer_number" to "Kundennummer",
                    "kunde.last_name" to "Nachname",
                    "debtor:by:customer_id.sales_invoice:by:debtor_id~count" to "Anzahl",
                    "debtor:by:customer_id.sales_invoice:by:debtor_id~sum" to "Umsatz",
                ),
            )
        assertEquals(
            """
            Kundennummer;Nachname;Anzahl;Umsatz
            K-1;Berger;2;120,50
            K-2;Claus;0;
            """.trimIndent(),
            result.csv(),
        )
    }

    /** `voucher` reaches no other registered table, so this subject has no relation column to offer. */
    @Test
    fun `gutschein - vouchers in issue order with both money columns`() {
        seed {
            voucher(1, "GS-1", original = "50.00", remaining = "50.00", createdAt = ts("2026-09-03T09:00"))
            voucher(2, "GS-2", original = "25.00", remaining = "0.00", createdAt = ts("2026-09-02T09:00"))
        }
        val result =
            export(
                "gutschein",
                listOf(
                    "gutschein.voucher_number" to "Nummer",
                    "gutschein.status" to "Status",
                    "gutschein.original_value" to "Ausgabewert",
                    "gutschein.remaining_value" to "Restwert",
                    "gutschein.created_at" to "Ausgegeben am",
                ),
            )
        assertEquals(
            """
            Nummer;Status;Ausgabewert;Restwert;Ausgegeben am
            GS-2;ACTIVE;25,00;0,00;2026-09-02
            GS-1;ACTIVE;50,00;50,00;2026-09-03
            """.trimIndent(),
            result.csv(),
        )
    }

    @Test
    fun `bill - receipts with the cashier's name over two hops and the summed VAT`() {
        seed {
            employee(uuid(1), "anna", "E-1")
            employeeInfo(1, uuid(1), "Anna", "Berger")
            bill(300, "B-1", endTime = ts("2026-09-05T12:00"), amount = "12.50", employeeId = uuid(1))
            billVat(1, 300, "1.20")
            billVat(2, 300, "0.80")
            bill(301, "B-2", endTime = ts("2026-09-06T12:00"), amount = "3.00", employeeId = uuid(1))
        }
        val result =
            export(
                "bill",
                listOf(
                    "bill.bill_number" to "Beleg",
                    "bill.end_time" to "Ende",
                    "bill.bill_amount" to "Betrag",
                    "employees:via:employee_id.employee_info:by:employee_id.last_name" to "Kassierer",
                    "bill_vat_detail:by:bill_id~sum" to "MwSt",
                ),
            )
        assertEquals(
            """
            Beleg;Ende;Betrag;Kassierer;MwSt
            B-1;2026-09-05;12,50;Berger;2,00
            B-2;2026-09-06;3,00;Berger;
            """.trimIndent(),
            result.csv(),
        )
    }

    @Test
    fun `kassenbuch - entries with their cash book by name and the line count`() {
        seed {
            cashBook(1, "Hauptkasse")
            kassenbuch(10, "KB-1", "50.00", cashBookId = 1, createdAt = ts("2026-09-05T12:00"))
            kassenbuchLine(1, 10, 1, "30.00")
            kassenbuchLine(2, 10, 2, "20.00")
            kassenbuch(11, "KB-2", "-5.00", cashBookId = 1, createdAt = ts("2026-09-06T12:00"))
        }
        val result =
            export(
                "kassenbuch",
                listOf(
                    "kassenbuch.beleg_nr" to "Beleg",
                    "kassenbuch.total_amount" to "Betrag",
                    "cash_book:via:cash_book_id.name" to "Kasse",
                    "kassenbuch_line_item:by:header_id~count" to "Positionen",
                ),
            )
        assertEquals(
            """
            Beleg;Betrag;Kasse;Positionen
            KB-1;50,00;Hauptkasse;2
            KB-2;-5,00;Hauptkasse;0
            """.trimIndent(),
            result.csv(),
        )
    }

    @Test
    fun `personal - staff with role and the personnel record's surname`() {
        seed {
            employee(uuid(1), "anna", "E-1", role = "CASHIER")
            employeeInfo(1, uuid(1), "Anna", "Berger")
            employee(uuid(2), "bruno", "E-2", role = "MANAGER", createdAt = ts("2026-09-02T08:00"))
        }
        val result =
            export(
                "personal",
                listOf(
                    "personal.employee_number" to "Nummer",
                    "personal.role" to "Rolle",
                    "employee_info:by:employee_id.last_name" to "Nachname",
                ),
            )
        assertEquals(
            """
            Nummer;Rolle;Nachname
            E-1;CASHIER;Berger
            E-2;MANAGER;
            """.trimIndent(),
            result.csv(),
        )
    }

    // ---- Review Focus ----

    /**
     * RF 1: money is summed in `BigDecimal`, never a float — `0.10 + 0.20` is `0,30`, the 15-digit total
     * keeps its cent, and ten `0.10`s are `1,00`, not `0,9999999999999999`.
     */
    @Test
    fun `RF1 - a money total over many rows is exact on both engines`() {
        seed {
            partner(1, "Eins")
            partner(2, "Zwei")
            partner(3, "Drei")
            debtor(21, 1)
            debtor(22, 2)
            debtor(23, 3)
            salesInvoice(401, "AR-1", total = "0.10", debtorId = 21)
            salesInvoice(402, "AR-2", total = "0.20", debtorId = 21)
            salesInvoice(403, "AR-3", total = "99999999999999.99", debtorId = 22)
            salesInvoice(404, "AR-4", total = "0.01", debtorId = 22)
            (1..10).forEach { salesInvoice(410L + it, "AR-1$it", total = "0.10", debtorId = 23) }
        }
        val result =
            export(
                "partner",
                listOf("partner.name" to "Name", "debtor:by:partner_id.sales_invoice:by:debtor_id~sum" to "Umsatz"),
            )
        assertEquals(
            """
            Name;Umsatz
            Eins;0,30
            Zwei;100000000000000,00
            Drei;1,00
            """.trimIndent(),
            result.csv(),
        )
    }

    /**
     * RF 2 on `sales_invoice`: "Nur offene" walks `open_amount` → `amount_due` → total, and only an
     * issued invoice is open. `0.00` and `-5.00` are not open — on SQLite they are TEXT, where a text
     * comparison would call `'0.00'` greater than `0`.
     */
    @Test
    fun `RF2 - Nur offene on outgoing invoices with zero, negative and NULL-cascade residuals`() {
        seed {
            salesInvoice(401, "AR-ZERO", total = "50.00", openAmount = "0.00")
            salesInvoice(402, "AR-NEG", total = "50.00", openAmount = "-5.00")
            salesInvoice(403, "AR-DUE", total = "50.00", amountDue = "12.50")
            salesInvoice(404, "AR-TOTAL", total = "7.00")
            salesInvoice(405, "AR-DUEZERO", total = "50.00", amountDue = "0.00")
            salesInvoice(406, "AR-NONE")
            salesInvoice(407, "AR-OPEN", total = "50.00", openAmount = "3.00")
            salesInvoice(408, "AR-DRAFT", status = "DRAFT", total = "50.00", openAmount = "3.00")
            salesInvoice(409, "AR-SMALL", total = "50.00", openAmount = "0.01")
            salesInvoice(410, "AR-TOTALZERO", total = "0.00")
        }
        val result =
            export(
                "sales_invoice",
                listOf("sales_invoice.invoice_number" to "Nummer", "sales_invoice.open_amount" to "Offen"),
                toggles = listOf("sales_invoice.open_only"),
            )
        assertEquals(
            """
            Nummer;Offen
            AR-DUE;
            AR-TOTAL;
            AR-OPEN;3,00
            AR-SMALL;0,01
            """.trimIndent(),
            result.csv(),
        )
    }

    /**
     * RF 2 on `invoice`: the same cascade, and an invoice with a booking that has a payment date is not
     * open — an invoice with no booking row at all is (the LEFT-joined `paid_at` is NULL).
     */
    @Test
    fun `RF2 - Nur offene on incoming invoices with zero, negative, NULL-cascade and paid residuals`() {
        seed {
            invoice(101, "ER-ZERO", total = "50.00", openAmount = "0.00")
            invoice(102, "ER-NEG", total = "50.00", openAmount = "-5.00")
            invoice(103, "ER-DUE", total = "50.00", amountDue = "12.50")
            invoice(104, "ER-TOTAL", total = "7.00")
            invoice(105, "ER-PAID", total = "50.00", openAmount = "3.00")
            invoiceBooking(205, 105, paidAt = ts("2026-09-20T00:00"))
            invoice(106, "ER-BOOKED", total = "50.00", openAmount = "3.00")
            invoiceBooking(206, 106, paidAt = null)
            invoice(107, "ER-DUEZERO", total = "9.00", amountDue = "0.00")
            invoice(108, "ER-UNBOOKED", total = "50.00", openAmount = "3.00")
        }
        val result =
            export(
                "invoice",
                listOf("invoice.invoice_number" to "Nummer", "invoice.tax_inclusive_total" to "Brutto"),
                toggles = listOf("invoice.unpaid_only"),
            )
        assertEquals(
            """
            Nummer;Brutto
            ER-DUE;50,00
            ER-TOTAL;7,00
            ER-BOOKED;50,00
            ER-UNBOOKED;50,00
            """.trimIndent(),
            result.csv(),
        )
    }

    /**
     * RF 3: both date bounds are inclusive, to the microsecond. A row stamped exactly at `dateTo` (and
     * one exactly at `dateFrom`) is in; a second later (or a second earlier) is out. On SQLite this only
     * holds because the bound is bound in the adapter's fixed-width text.
     */
    @Test
    fun `RF3 - a row at exactly dateTo is included`() {
        seed {
            partner(1, "Genau Ende", createdAt = ts("2026-09-30T18:00"))
            partner(2, "Nach Ende", createdAt = ts("2026-09-30T18:00:01"))
            partner(3, "Genau Anfang", createdAt = ts("2026-09-01T00:00"))
            partner(4, "Vor Anfang", createdAt = ts("2026-08-31T23:59:59"))
            partner(5, "Knapp davor", createdAt = ts("2026-09-30T17:59:59.999999"))
        }
        val result =
            export(
                "partner",
                listOf("partner.name" to "Name", "partner.created_at" to "Angelegt"),
                dateFrom = "2026-09-01T00:00",
                dateTo = "2026-09-30T18:00",
            )
        assertEquals(
            """
            Name;Angelegt
            Genau Anfang;2026-09-01
            Knapp davor;2026-09-30
            Genau Ende;2026-09-30
            """.trimIndent(),
            result.csv(),
        )
    }

    /**
     * RF 4: 600 partners with two IBANs each, so the `LIST` detail query runs in two chunks (500 + 100).
     * Each row carries its own two IBANs — rows 500 and 501 sit on either side of the chunk border.
     */
    @Test
    fun `RF4 - a LIST column over 600 rows attaches every value to its own row across the chunk border`() {
        fun name(i: Int) = "P" + i.toString().padStart(3, '0')

        fun iban(
            i: Int,
            suffix: Char,
        ) = "DE" + i.toString().padStart(3, '0') + suffix
        seed {
            (1..600).forEach { i ->
                partner(i.toLong(), name(i))
                // Inserted out of order: the list is ordered by the IBAN, not by insertion.
                bankAccount(2L * i, i.toLong(), iban(i, 'B'))
                bankAccount(2L * i + 1, i.toLong(), iban(i, 'A'))
            }
        }
        val result =
            export(
                "partner",
                listOf(
                    "partner.name" to "Name",
                    "supplier_bank_account:by:partner_id~list" to "IBANs",
                    "supplier_bank_account:by:partner_id~count" to "Anzahl",
                ),
            )
        val lines = result.csv().lines()
        assertEquals("P500;DE500A, DE500B;2", lines[500])
        assertEquals("P501;DE501A, DE501B;2", lines[501])
        assertEquals(
            (listOf("Name;IBANs;Anzahl") + (1..600).map { "${name(it)};${iban(it, 'A')}, ${iban(it, 'B')};2" }).joinToString("\n"),
            result.csv(),
        )
    }

    /**
     * `LIST` is ordered by its order column (the IBAN itself), per row: values inserted out of order
     * come out sorted, and a value shared by two rows (a tie across anchors) lands on each of them.
     *
     * A tie *within* one row cannot be built on this catalogue: the only LIST orders by its own value
     * and `(partner_id, iban)` is unique, so Decision 4's value tie-break is pinned by the renderer's
     * unit test instead.
     */
    @Test
    fun `LIST order with a tie across rows`() {
        seed {
            partner(1, "Eins")
            partner(2, "Zwei")
            partner(3, "Drei")
            bankAccount(11, 1, "DE03")
            bankAccount(12, 1, "DE01")
            bankAccount(13, 1, "DE02")
            bankAccount(21, 2, "DE01")
        }
        val result = export("partner", listOf("partner.name" to "Name", "supplier_bank_account:by:partner_id~list" to "IBANs"))
        assertEquals(
            """
            Name;IBANs
            Eins;DE01, DE02, DE03
            Zwei;DE01
            Drei;
            """.trimIndent(),
            result.csv(),
        )
    }

    /**
     * No related rows: `COUNT` is `0`, `SUM` and `LIST` are blank — "no invoices" is not "invoices
     * totalling nothing". A related row whose summed value is NULL counts, but adds nothing to the sum.
     */
    @Test
    fun `COUNT of no related rows is 0 and SUM of none is blank`() {
        seed {
            partner(1, "Ohne Rechnung")
            supplier(10, 1)
            partner(2, "Ohne Rolle")
            partner(3, "Rechnung ohne Betrag")
            supplier(30, 3)
            invoice(300, "ER-1", supplierId = 30, total = null)
        }
        val result =
            export(
                "partner",
                listOf(
                    "partner.name" to "Name",
                    "supplier:by:partner_id.invoice:by:supplier_id~count" to "Anzahl",
                    "supplier:by:partner_id.invoice:by:supplier_id~sum" to "Summe",
                    "supplier_bank_account:by:partner_id~count" to "Konten",
                    "supplier_bank_account:by:partner_id~list" to "IBANs",
                ),
            )
        assertEquals(
            """
            Name;Anzahl;Summe;Konten;IBANs
            Ohne Rechnung;0;;0;
            Ohne Rolle;0;;0;
            Rechnung ohne Betrag;1;;0;
            """.trimIndent(),
            result.csv(),
        )
    }

    /**
     * An `@period` aggregate counts only related rows whose period column lies in the definition's range
     * (bounds inclusive, NULL out); its `(gesamt)` twin counts them all — on the SQL `COUNT`/`MIN` and on
     * the Kotlin-reduced `SUM`.
     */
    @Test
    fun `a period-scoped aggregate against its gesamt twin`() {
        seed {
            partner(1, "Eins")
            supplier(10, 1)
            invoice(100, "ER-AUG", supplierId = 10, issueDate = ts("2026-08-15T00:00"), total = "100.00")
            invoice(101, "ER-SEP", supplierId = 10, issueDate = ts("2026-09-10T00:00"), total = "10.00")
            invoice(102, "ER-ENDE", supplierId = 10, issueDate = ts("2026-09-30T18:00"), total = "1.00")
            invoice(103, "ER-OHNE", supplierId = 10, issueDate = null, total = "1000.00")
            invoice(104, "ER-OKT", supplierId = 10, issueDate = ts("2026-10-01T00:00"), total = "0.10")
            partner(2, "Zwei", createdAt = ts("2026-09-02T08:00"))
        }
        val path = "supplier:by:partner_id.invoice:by:supplier_id"
        val result =
            export(
                "partner",
                listOf(
                    "partner.name" to "Name",
                    "$path~count@period" to "Anzahl Zeitraum",
                    "$path~count" to "Anzahl gesamt",
                    "$path~sum@period" to "Summe Zeitraum",
                    "$path~sum" to "Summe gesamt",
                    "$path~first@period" to "Erste Zeitraum",
                ),
                dateFrom = "2026-09-01T00:00",
                dateTo = "2026-09-30T18:00",
            )
        assertEquals(
            """
            Name;Anzahl Zeitraum;Anzahl gesamt;Summe Zeitraum;Summe gesamt;Erste Zeitraum
            Eins;2;5;11,00;1111,10;2026-09-10
            Zwei;0;0;;;
            """.trimIndent(),
            result.csv(),
        )
    }

    /** The subject's date column sorts NULL last on both engines (SQLite would sort it first). */
    @Test
    fun `a NULL date sorts last`() {
        seed {
            invoice(1, "ER-OHNE", issueDate = null)
            invoice(2, "ER-SPAET", issueDate = ts("2026-09-12T00:00"))
            invoice(3, "ER-FRUEH", issueDate = ts("2026-09-11T00:00"))
        }
        val result = export("invoice", listOf("invoice.invoice_number" to "Nummer", "invoice.issue_date" to "Datum"))
        assertEquals(
            """
            Nummer;Datum
            ER-FRUEH;2026-09-11
            ER-SPAET;2026-09-12
            ER-OHNE;
            """.trimIndent(),
            result.csv(),
        )
    }

    /** Another shop's partner is not exported (nor is a merged-away one, the subject's base predicate). */
    @Test
    fun `the shop filter excludes shop 2's partner`() {
        seed {
            partner(1, "Eigen")
            partner(2, "Fremd", shopId = ExportFixtures.OTHER_SHOP)
            partner(3, "Verschmolzen", mergedInto = 1)
        }
        val result = export("partner", listOf("partner.name" to "Name"))
        assertEquals(
            """
            Name
            Eigen
            """.trimIndent(),
            result.csv(),
        )
    }

    /** The cap keeps the earliest rows and says it cut; exactly the cap is not a truncation. */
    @Test
    fun `rowCap 3 writes 3 rows and reports truncated`() {
        seed { (1..5).forEach { bill(it.toLong(), "B-$it", endTime = ts("2026-09-0${it}T12:00")) } }
        val capped = export("bill", listOf("bill.bill_number" to "Beleg"), rowCap = 3)
        assertEquals(
            """
            Beleg
            B-1
            B-2
            B-3
            """.trimIndent(),
            capped.csv(),
        )
        assertEquals(3, capped.rowCount)
        assertTrue(capped.truncated)

        val exact = export("bill", listOf("bill.bill_number" to "Beleg"), rowCap = 5)
        assertEquals(5, exact.rowCount)
        assertFalse(exact.truncated)
    }

    @Test
    fun `the training-bill toggle drops training receipts`() {
        seed {
            bill(1, "B-1", endTime = ts("2026-09-01T12:00"))
            bill(2, "B-2", endTime = ts("2026-09-02T12:00"), training = true)
            bill(3, "B-3", endTime = ts("2026-09-03T12:00"))
        }
        val fields = listOf("bill.bill_number" to "Beleg", "bill.is_training" to "Schulung")
        assertEquals(
            """
            Beleg;Schulung
            B-1;Nein
            B-2;Ja
            B-3;Nein
            """.trimIndent(),
            export("bill", fields).csv(),
        )
        assertEquals(
            """
            Beleg;Schulung
            B-1;Nein
            B-3;Nein
            """.trimIndent(),
            export("bill", fields, toggles = listOf("bill.exclude_training")).csv(),
        )
    }

    @Test
    fun `the staff subject excludes the terminal-device account`() {
        seed {
            employee(uuid(1), "anna", "E-1")
            employee(uuid(2), "terminal-device", "E-DEV", createdAt = ts("2026-09-02T08:00"))
            employee(uuid(3), "bruno", "E-2", createdAt = ts("2026-09-03T08:00"))
        }
        val result = export("personal", listOf("personal.employee_number" to "Nummer"))
        assertEquals(
            """
            Nummer
            E-1
            E-2
            """.trimIndent(),
            result.csv(),
        )
    }

    /** The one shop every export runs for; the service asks only for [ShopInfoRepository.first]. */
    private object ShopOne : ShopInfoRepository {
        private val record =
            ShopInfoRecord(
                shopId = ExportFixtures.SHOP,
                shopName = "Testladen",
                companyName = null,
                shopAddress = "Hauptstraße 1",
                shopCity = "Berlin",
                zipCode = 10115,
                ustIdNr = null,
                shopCountry = "DE",
                shopPhone = "030 1234",
                shopTaxNumber = null,
                shopBankName = null,
                shopBankBic = null,
                shopBankIBAN = null,
                shopEmail = null,
                shopTimezone = "Europe/Berlin",
                shopWebsite = null,
                restaurantMode = true,
                kioskMode = false,
                logoUrl = null,
                createAt = LocalDateTime(2026, 1, 1, 0, 0),
            )

        override fun first(): ShopInfoRecord = record

        override fun findAll(): List<ShopInfoRecord> = listOf(record)

        override fun findById(shopId: Long): ShopInfoRecord? = record.takeIf { it.shopId == shopId }

        override fun findByNameContaining(query: String): List<ShopInfoRecord> = unused()

        override fun findByCity(city: String): List<ShopInfoRecord> = unused()

        override fun findByCountry(country: String): List<ShopInfoRecord> = unused()

        override fun create(request: ShopInfoDto.CreateShopInfoRequestDto): ShopInfoRecord = unused()

        override fun update(
            shopId: Long,
            request: ShopInfoDto.UpdateShopInfoRequestDto,
        ): ShopInfoRecord = unused()

        override fun delete(shopId: Long): Unit = unused()

        override fun deleteAll(): Int = unused()

        override fun exists(shopId: Long): Boolean = shopId == record.shopId

        override fun count(): Long = 1

        private fun unused(): Nothing = error("The export runner does not call this")
    }

    companion object {
        private val HELD: Set<Capability> = Capability.entries.toSet()

        /** The tables the fixtures write: every table the export catalogue registers. */
        val fixtureTables: Set<String> = ExportTableRegistry.entries.map { it.table }.toSet()

        /**
         * The production schema as a fresh install creates it: [PostgresBaseline] on an empty database
         * (as `ExportForeignKeysPostgresTest` builds it), cross-area foreign keys and check constraints
         * included. Built once per test JVM; the Postgres leg runs on it, the SQLite leg mirrors its
         * [productionTables].
         */
        val productionDataSource: DataSource by lazy {
            EmbeddedPostgresServer.newDatabaseFromTemplate("baseline", PostgresBaseline::apply)
        }

        /** [productionDataSource]'s tables, as `SchemaSnapshot` reads them. */
        val productionTables: List<TableShape> by lazy { SchemaSnapshot.ofPostgres(productionDataSource) }
    }
}
