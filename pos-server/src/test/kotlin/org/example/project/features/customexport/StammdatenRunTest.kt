package org.example.project.features.customexport

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.customexport.CustomExportDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.voucher.VoucherStatus
import org.example.project.features.customer.domain.models.NewCustomer
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.debtorRow
import org.example.project.testutils.seed.documents.partnerRow
import org.example.project.testutils.seed.documents.salesInvoiceRow
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The three Stammdaten subjects, run end to end through the CSV writer.
 *
 * They were registered with catalogue-level proof only — the keys, the labels, the capabilities and
 * the cardinalities were asserted, and nothing ever produced a file. That is a real gap rather than a
 * tidiness one: this feature's whole promise is that the *file* is right, and a catalogue test
 * exercises neither `renderCell`, nor the decimal comma money path, nor the formula guard, nor the
 * row count that a to-many relation would silently multiply.
 *
 * So each test below seeds a couple of rows, saves a definition, runs it and asserts the **exact CSV
 * lines**. Rows are compared as a set wherever there is more than one, because the runner emits no
 * `ORDER BY` — the column order is the definition's and is asserted, the row order is the database's
 * and is not something to pin.
 */
@Tag("testdb")
@DisplayName("Stammdaten subjects, end to end")
class StammdatenRunTest {
    /**
     * Produkte: the article list with its Warengruppe, which is the point of registering the category
     * table rather than the `category_id` column — the file says "Speisen", not "17".
     *
     * `Preis` is the MONEY column: `product.price` is a `decimal(19,4)`, stored here as `23.8000`, and
     * it must reach the file as `23,80` — scale 2 and a decimal comma, or German Excel imports the
     * column as text that will not sum.
     */
    @Test
    fun `a Produkte export writes the article list with its category and a money column`() {
        exportTest { shop ->
            val service = customExportService()
            val speisen = category("Speisen")
            val getraenke = category("Getränke")
            product(speisen, number = "ART-1", name = "Wiener Schnitzel", price = "23.8000")
            product(getraenke, number = "ART-2", name = "Apfelschorle", price = "4.5000")

            val saved = service.save(productRequest(), setOf(Capability.CATALOG_READ), "admin")
            val result = service.run(saved.id, setOf(Capability.CATALOG_READ))
            val lines = result.bytes.asCsvLines()

            assertEquals(2, result.rowCount, "one row per article")
            assertEquals(3, lines.size, "heading plus two data rows, counted in the produced file")
            assertEquals("Artikelnummer;Bezeichnung;Preis;Warengruppe", lines.first())
            assertEquals(
                setOf(
                    "ART-1;Wiener Schnitzel;23,80;Speisen",
                    "ART-2;Apfelschorle;4,50;Getränke",
                ),
                lines.drop(1).toSet(),
                "the price is scale 2 with a decimal comma, and the category arrives by name " +
                    "through the join rather than as its id",
            )
        }
    }

    /**
     * Kunden, with the one money figure the subject has: `Umsatz`, summed over the outgoing invoices
     * reached through the customer's debtor role.
     *
     * That relation is to-many — `debtor.customer_id` carries a plain index — so it is the row count
     * that matters here as much as the value. A customer with two invoices must stay **one** row; a
     * joined to-many would give a plausible-looking file with three data rows and the customer's name
     * repeated.
     *
     * The second customer proves the other half of the contract: `0` for a count of nothing, and a
     * **blank** for a sum of nothing, because "no invoices" and "invoices totalling nothing" are
     * different facts.
     */
    @Test
    fun `a Kunden export stays one row per customer and carries the summed revenue`() {
        val held = setOf(Capability.CUSTOMER_LIST, Capability.DEBTOR_READ, Capability.INVOICE_READ)
        exportTest { shop ->
            val service = customExportService()
            val anna = customer(number = "K-1", first = "Anna", last = "Berger")
            customer(number = "K-2", first = "Bruno", last = "Claus")
            val partner = partner(shop, "Berger GmbH")
            val debtor = debtor(shop, partner, anna)
            salesInvoice(shop, debtor, number = "AR-1", gross = "100.00")
            salesInvoice(shop, debtor, number = "AR-2", gross = "20.50")

            val saved = service.save(customerRequest(), held, "admin")
            val result = service.run(saved.id, held)
            val lines = result.bytes.asCsvLines()

            assertEquals(2, result.rowCount, "two customers, and the two invoices must not add a row")
            assertEquals(3, lines.size)
            assertEquals("Kundennummer;Nachname;Anzahl;Umsatz", lines.first())
            assertEquals(
                setOf("K-1;Berger;2;120,50", "K-2;Claus;0;"),
                lines.drop(1).toSet(),
                "the customer with invoices carries a decimal-comma total; the one without reads " +
                    "0 and an empty cell, never 0,00",
            )
        }
    }

    /**
     * Gutscheine: the outstanding-liability list.
     *
     * `Restwert` is the MONEY column and is `decimal(10,2)`, so this is the second of the two decimal
     * precisions the catalogue declares MONEY over — both must render the same way. The spent
     * voucher's `Restwert` of `0.00` is asserted as `0,00` rather than as a blank: a voucher with
     * nothing left on it is a different fact from a voucher we know nothing about, and only a value
     * read off a column can say which.
     *
     * Seeding one costs an `order_item`, because `voucher.order_item_id` is NOT NULL — a voucher in
     * this schema is always something that was sold. The chain is table session → product → VAT, all
     * of which the fixtures already build.
     */
    @Test
    fun `a Gutscheine export writes the issued and remaining values`() {
        val held = setOf(Capability.VOUCHER_REPORT)
        exportTest { shop ->
            val service = customExportService()
            val item = orderItem()
            voucher(item, number = "GS-1", original = "50.00", remaining = "50.00", VoucherStatus.ACTIVE)
            voucher(item, number = "GS-2", original = "25.00", remaining = "0.00", VoucherStatus.ACTIVE)

            val saved = service.save(voucherRequest(), held, "admin")
            val result = service.run(saved.id, held)
            val lines = result.bytes.asCsvLines()

            assertEquals(2, result.rowCount)
            assertEquals(3, lines.size)
            assertEquals("Nummer;Status;Ausgabewert;Restwert;Ausgegeben am", lines.first())
            assertEquals(
                setOf(
                    "GS-1;ACTIVE;50,00;50,00;2026-03-01",
                    "GS-2;ACTIVE;25,00;0,00;2026-03-01",
                ),
                lines.drop(1).toSet(),
                "both money columns carry a decimal comma at scale 2, and the issue date is a " +
                    "date rather than the driver's timestamp",
            )
        }
    }

    private fun productRequest() =
        CustomExportDto.SaveDefinitionRequestDto(
            name = "Artikelliste",
            subjectKey = "produkt",
            fields =
                listOf(
                    CustomExportDto.DefinitionFieldDto("produkt.product_number", 0, "Artikelnummer"),
                    CustomExportDto.DefinitionFieldDto("produkt.name", 1, "Bezeichnung"),
                    CustomExportDto.DefinitionFieldDto("produkt.price", 2, "Preis"),
                    CustomExportDto.DefinitionFieldDto("product_category:via:category_id.name", 3, "Warengruppe"),
                ),
        )

    private fun customerRequest() =
        CustomExportDto.SaveDefinitionRequestDto(
            name = "Kundenumsatz",
            subjectKey = "kunde",
            fields =
                listOf(
                    CustomExportDto.DefinitionFieldDto("kunde.customer_number", 0, "Kundennummer"),
                    CustomExportDto.DefinitionFieldDto("kunde.last_name", 1, "Nachname"),
                    CustomExportDto.DefinitionFieldDto("debtor:by:customer_id.sales_invoice:by:debtor_id~count", 2, "Anzahl"),
                    CustomExportDto.DefinitionFieldDto("debtor:by:customer_id.sales_invoice:by:debtor_id~sum", 3, "Umsatz"),
                ),
        )

    private fun voucherRequest() =
        CustomExportDto.SaveDefinitionRequestDto(
            name = "Gutscheinliste",
            subjectKey = "gutschein",
            fields =
                listOf(
                    CustomExportDto.DefinitionFieldDto("gutschein.voucher_number", 0, "Nummer"),
                    CustomExportDto.DefinitionFieldDto("gutschein.status", 1, "Status"),
                    CustomExportDto.DefinitionFieldDto("gutschein.original_value", 2, "Ausgabewert"),
                    CustomExportDto.DefinitionFieldDto("gutschein.remaining_value", 3, "Restwert"),
                    CustomExportDto.DefinitionFieldDto("gutschein.created_at", 4, "Ausgegeben am"),
                ),
        )

    /** A product category through `ProductCategoryRepository.create` (sort position 1, as the old row had). */
    private fun TestDbScope.category(name: String): Int = seed.category(name).id

    private fun TestDbScope.product(
        category: Int,
        number: String,
        name: String,
        price: String,
    ) {
        seed.product(category, name = name, productNumber = number, price = price)
    }

    /** Through `CustomerRepository.create`; `created_at` is no column the customer export writes. */
    private fun TestDbScope.customer(
        number: String,
        first: String,
        last: String,
    ): UUID =
        seed.write {
            seed
                .repository<CustomerRepository>()
                .create(NewCustomer(number, first, last, email = null, phone = null, notes = null, marketingConsent = false, dataProcessingConsent = true))
                .id
        }

    private fun TestDbScope.partner(
        shop: Long,
        name: String,
    ): Long = seed.partnerRow(shop, name, createdAt = STAMP)

    /** The debtor role is the middle table the customer's revenue aggregate correlates through. */
    private fun TestDbScope.debtor(
        shop: Long,
        partner: Long,
        customer: UUID,
    ): Long = seed.debtorRow(shop, partner, customer)

    private fun TestDbScope.salesInvoice(
        shop: Long,
        debtor: Long,
        number: String,
        gross: String,
    ) {
        seed.salesInvoiceRow(shop, number, debtorId = debtor, buyerName = "Kunde $number", gross = gross, stamp = STAMP)
    }

    /** `voucher.order_item_id` is NOT NULL, so a voucher needs a sold line to hang off. */
    private fun TestDbScope.orderItem(): Long {
        val vat = seed.defaultVatRates().first()
        val category = category("Gutscheine")
        val session = seed.tableWithSession(tableNumber = "GS1")
        val product = seed.product(category, name = "Gutschein", productNumber = "GS-PRD", price = "50.0000")
        return seed.orderItem(session.sessionId, product.id, price = "50.0000", vatId = vat, status = ItemStatus.PAID)
    }

    /** A row, not `VoucherRepository.create`: the issue date and the remaining value are the fixture's. */
    private fun TestDbScope.voucher(
        orderItem: Long,
        number: String,
        original: String,
        remaining: String,
        status: VoucherStatus,
    ) {
        seed.rows.insert(
            "voucher",
            "order_item_id" to orderItem,
            "voucher_number" to number,
            "original_value" to BigDecimal(original),
            "remaining_value" to BigDecimal(remaining),
            "status" to status,
            "created_at" to STAMP,
        )
    }

    private companion object {
        /** One fixed instant for every seeded row, so a date cell is an assertion rather than a guess. */
        val STAMP: LocalDateTime = LocalDateTime.parse("2026-03-01T10:00")
    }
}
