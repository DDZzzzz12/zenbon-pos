package org.example.project.utils.builder

import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.product.ProductDto
import org.example.project.core.domain.enums.tse.ProcessType
import org.example.project.features.bill.mapper.forSale
import org.example.project.features.order.mapper.negativeItemQuantity
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.fiscal.paymentRow
import org.example.project.testutils.seed.sales.billRepositories
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Anhang I processData conventions (audit C3, H14, C1, TSER-15/16):
 * - Bestellung-V1: line separator `\r`, `<Preis>` = Brutto-EINZELpreis.
 * - Kassenbeleg-V1 Zahlungen: accumulated per (Art, Währung); 0.00 entries omitted.
 * - Amounts: exactly two decimals, further places TRUNCATED (not rounded).
 * - MZ-voucher redemption: negative 0%-bucket line, never a payment entry.
 * - VAT buckets accept current AND historical §12/§24 rates.
 *
 * On TestDb since step 5 S4j: the Kassenbeleg cases write their bill, payments and VAT rows as rows (chosen shapes no
 * service writes) and build the Beleg as production does, `buildKassenbeleg(KassenbelegInput.forSale(records))`,
 * instead of through the entity overload of `ProcessDataBuilder.build`. Every expected payload is unchanged.
 */
@Tag("testdb")
@DisplayName("ProcessDataBuilder — Anhang I conventions")
class ProcessDataBuilderComplianceTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    // ---------- Bestellung-V1 ----------

    /**
     * @param unit  base unitPrice (UI-facing; must NOT be what Bestellung-V1 signs)
     * @param total line total (finalPrice × quantity; UI-facing)
     * @param charged per-unit CHARGED gross incl. priced options and line discount, un-rounded
     *        (the Anhang I p. 117 „Brutto-Einzelpreis der Bestellzeile" the line must sign);
     *        defaults to [unit] for the no-extras/no-discount case.
     */
    private fun orderItem(
        qty: Int,
        unit: String,
        total: String,
        name: String,
        charged: String = unit,
    ) = OrderItemDto.OrderItemResponseDto(
        orderItemIds = listOf(1L),
        ordersId = setOf(1L),
        product =
            ProductDto.OrderItemProductDto(
                productId = 1L,
                productNumber = "P1",
                productName = name,
                productType = "FOOD",
            ),
        unitPrice = unit,
        finalPrice = total,
        chargedUnitPrice = charged,
        itemStatus = "OPEN",
        vatClass = "A",
        vatRate = "0.19",
        customPrice = false,
        discount = 1.0,
        takeAway = false,
        transferred = false,
        quantity = qty,
    )

    @Test
    fun `order processData signs the charged unit price and CR separators`() {
        val pd =
            ProcessDataBuilder.build(
                processType = ProcessType.BESTELLUNG_V1,
                items =
                    listOf(
                        orderItem(2, "3.99", "7.98", "Eisbecher \"Himbeere\""),
                        orderItem(1, "2.99", "2.99", "Eiskaffee"),
                    ),
            )
        // No extras/discount: charged == base unit price.
        assertEquals("2;\"Eisbecher \"\"Himbeere\"\"\";3.99\r1;\"Eiskaffee\";2.99", pd)
    }

    /**
     * m20: a CR or LF inside a product name must not reach the signed payload intact.
     *
     * Anhang I p. 116 defines the Bestellung payload as CSV with „\r" as the Zeilentrennzeichen,
     * and specifies exactly ONE escape: „Jedes Anführungszeichen in der Beschreibung selbst, ist
     * durch zwei Anführungszeichen zu ersetzen." It says nothing about embedded CR — so unlike
     * RFC 4180 CSV, it never establishes that encapsulation protects the row separator. A verifier
     * that implements the spec's own wording literally (split on \r, then on ;) reads
     * `"Cola\rPepsi"` as a phantom second Bestellzeile with a missing price column.
     *
     * Nothing stops such a name existing: `ProductDto.validate()` only checks `isNotBlank()` and a
     * 255-char limit, and names arrive as JSON strings and via CSV import, both of which carry
     * control characters happily.
     *
     * This one is worse than the CSV-side equivalent it mirrors. `lines.csv` can be regenerated
     * with a fixed exporter; a signed payload cannot — it is in the WORM permanently, ambiguous
     * forever.
     *
     * The substitution deliberately matches `DsfinvkCsvUtils.escapeString` (CONT-7) character for
     * character. The same product name is exported as ARTIKELTEXT in lines.csv, and a
     * TAR-vs-DSFinV-K reconciliation compares them: diverging on whitespace would trade a parsing
     * bug for a mismatch bug.
     */
    @Test
    fun `a newline in a product name cannot forge a Bestellzeile`() {
        val pd =
            ProcessDataBuilder.build(
                processType = ProcessType.BESTELLUNG_V1,
                items =
                    listOf(
                        orderItem(1, "3.00", "3.00", "Cola\rPepsi"),
                        orderItem(1, "4.00", "4.00", "Wasser\r\nStill"),
                        orderItem(1, "5.00", "5.00", "Saft\nApfel"),
                    ),
            )

        assertEquals(
            "1;\"Cola Pepsi\";3.00\r1;\"Wasser Still\";4.00\r1;\"Saft Apfel\";5.00",
            pd,
            "each item must contribute exactly one Bestellzeile; a CR/LF in the name must be " +
                "neutralised BEFORE signing, because the WORM cannot be corrected afterwards",
        )
        assertEquals(
            2,
            pd.count { it == '\r' },
            "three items = two row separators. Any more means a product name forged a row.",
        )
    }

    @Test
    fun `order processData signs the charged price incl priced extras, not the bare base`() {
        // Pizza base 12.00 + priced extra +2.00 → charged per-unit 14.00 (TSER-6).
        val pd =
            ProcessDataBuilder.build(
                processType = ProcessType.BESTELLUNG_V1,
                items = listOf(orderItem(1, "12.00", "14.00", "Pizza", charged = "14.00")),
            )
        assertEquals("1;\"Pizza\";14.00", pd)
    }

    @Test
    fun `order processData signs the charged price after line discount, not the bare base`() {
        // Pizza base 12.00, 0.95 line discount → charged per-unit 11.40 (TSER-6).
        val pd =
            ProcessDataBuilder.build(
                processType = ProcessType.BESTELLUNG_V1,
                items = listOf(orderItem(1, "12.00", "11.40", "Pizza", charged = "11.40")),
            )
        assertEquals("1;\"Pizza\";11.40", pd)
    }

    @Test
    fun `order processData truncates the charged price to two decimals, never rounds`() {
        // Charged per-unit 12.005 → TRUNCATE to 12.00 (Anhang I), not HALF_UP 12.01.
        val pd =
            ProcessDataBuilder.build(
                processType = ProcessType.BESTELLUNG_V1,
                items = listOf(orderItem(1, "12.00", "12.00", "Pizza", charged = "12.005")),
            )
        assertEquals("1;\"Pizza\";12.00", pd)
    }

    @Test
    fun `cancellation negates Menge only, price stays the positive Brutto-Einzelpreis`() {
        // Cancelling 2×12.00: reversal sign lives in MENGE (−2); Preis stays +12.00 (TSER-7).
        // The old .negativeItemPrice() double-negation signed -2;"X";-12.00 (= +24.00 total),
        // misrepresenting the reversal as a positive order.
        val cancelled =
            listOf(orderItem(2, "12.00", "24.00", "Pizza", charged = "12.00")).negativeItemQuantity()
        val pd =
            ProcessDataBuilder.build(
                processType = ProcessType.BESTELLUNG_V1,
                items = cancelled,
            )
        assertEquals("-2;\"Pizza\";12.00", pd)
    }

    @Test
    fun `deposit-return cancellation keeps the single negative price, never double-signs`() {
        // Original deposit-return line: Menge +1 / chargedUnitPrice −0.25. Its cancellation
        // negates the Menge → −1, price stays −0.25 → "-1;"Leergut";-0.25" (valid single sign).
        // The old .negativeItemPrice() string-prefixed to "--0.25" → malformed/unparseable (TSER-7).
        val cancelled =
            listOf(orderItem(1, "-0.25", "-0.25", "Leergut", charged = "-0.25")).negativeItemQuantity()
        val pd =
            ProcessDataBuilder.build(
                processType = ProcessType.BESTELLUNG_V1,
                items = cancelled,
            )
        assertEquals("-1;\"Leergut\";-0.25", pd)
        assertTrue(!pd.contains("--"), "must not contain a double-negation token, got $pd")
    }

    // ---------- Kassenbeleg-V1 ----------

    private class Seed(
        val bill: Long,
        val cash: (String) -> Long,
        val unbar: (String) -> Long,
        val voucher: (String) -> Long,
        val vat: (String, String) -> Unit,
        /** The Kassenbeleg of [bill] with its VAT rows (when [withVat]) and the payments [paymentIds], in that order. */
        val kassenbeleg: (withVat: Boolean, paymentIds: List<Long>) -> String,
    )

    private fun <T> seeded(block: Seed.() -> T): T {
        val seed = db.seed
        val admin = seed.admin()
        seed.shop()
        val cashType = seed.paymentType("Cash", isCash = true)
        val cardType = seed.paymentType("Card", isCash = false)
        val voucherType = seed.paymentType("Voucher", isCash = false, isVoucher = true)
        val vats = seed.defaultVatRates().zip(listOf("0.19", "0.07"))
        val tws = seed.tableWithSession("PDB1")
        val now = currentTimeStamp()
        val bill = seed.billRow(employeeId = admin.id, sessionId = tws.sessionId, billNumber = "PDB-1", billAmount = "100.00", startTime = now)

        fun pay(
            typeId: Long,
            amount: String,
        ): Long = seed.paymentRow(billId = bill, paymentTypeId = typeId, amount = amount, paymentTime = now)

        fun vatDetail(
            rate: String,
            gross: String,
        ) {
            val vat =
                vats.firstOrNull { BigDecimal(it.second).compareTo(BigDecimal(rate)) == 0 }?.first
                    ?: seed.vat("H" + rate.replace("0.", "").take(4), "Hist-$rate", rate)
            val grossBd = BigDecimal(gross)
            val net = grossBd.divide(BigDecimal.ONE + BigDecimal(rate), 4, java.math.RoundingMode.HALF_UP)
            seed.rows.insert(
                "bill_vat_detail",
                "bill_id" to bill,
                "vat_id" to vat,
                "total_amount" to grossBd,
                "net_amount" to net,
                "vat_amount" to grossBd - net,
            )
        }

        val repositories = seed.billRepositories()

        fun kassenbeleg(
            withVat: Boolean,
            paymentIds: List<Long>,
        ): String =
            seed.read {
                val payments = repositories.payments.byBill(bill).associateBy { it.id }
                ProcessDataBuilder.buildKassenbeleg(
                    KassenbelegInput.forSale(
                        repositories.bills.findRecord(bill)!!,
                        if (withVat) repositories.vatDetails.byBill(bill) else emptyList(),
                        paymentIds.map { payments.getValue(it) },
                    ),
                )
            }
        return Seed(
            bill = bill,
            cash = { pay(cashType.id, it) },
            unbar = { pay(cardType.id, it) },
            voucher = { pay(voucherType.id, it) },
            vat = { rate, gross -> vatDetail(rate, gross) },
            kassenbeleg = ::kassenbeleg,
        ).block()
    }

    @Test
    fun `same-kind payments accumulate and zero entries are omitted`() {
        val pd =
            seeded {
                // Zahlartwechsel Bar → Bar+Unbar: −100 Bar, +60 Bar, +40 Unbar
                val payments = listOf(cash("-100.00"), cash("60.00"), unbar("40.00"))
                kassenbeleg(false, payments)
            }
        assertEquals("Beleg^0.00_0.00_0.00_0.00_0.00^-40.00:Bar_40.00:Unbar", pd)
    }

    @Test
    fun `card-to-card change omits the accumulated zero unbar entry`() {
        val pd =
            seeded {
                val payments = listOf(unbar("-100.00"), unbar("100.00"))
                kassenbeleg(false, payments)
            }
        assertEquals("Beleg^0.00_0.00_0.00_0.00_0.00^", pd)
    }

    @Test
    fun `amounts truncate instead of rounding half-up`() {
        val pd =
            seeded {
                vat("0.19", "3.4950")
                kassenbeleg(true, listOf(cash("3.49")))
            }
        assertTrue(pd.startsWith("Beleg^3.49_"), "3.4950 must truncate to 3.49, got $pd")
    }

    @Test
    fun `voucher redemption signs as negative 0-percent bucket, not as Unbar`() {
        val pd =
            seeded {
                vat("0.19", "60.00")
                vat("0.07", "60.00")
                kassenbeleg(true, listOf(cash("20.00"), voucher("100.00")))
            }
        assertEquals("Beleg^60.00_60.00_0.00_0.00_-100.00^20.00:Bar", pd)
    }

    @Test
    fun `historical and average rates land in their Anhang I buckets`() {
        val pd =
            seeded {
                vat("0.16", "10.00") // historical general → bucket 1
                vat("0.05", "20.00") // historical reduced → bucket 2
                vat("0.084", "30.00") // §24(1) Nr.3 → bucket 3
                kassenbeleg(true, listOf(cash("60.00")))
            }
        assertEquals("Beleg^10.00_20.00_30.00_0.00_0.00^60.00:Bar", pd)
    }

    /**
     * Anhang B p. 46: an `AVBelegabbruch` covers „alle Vorgänge, die nach Transaktionsbeginn
     * abgebrochen werden", and „Eine tatsächliche Bezahlung darf im Zusammenhang mit diesem
     * Vorgangstyp nicht erfolgen." Anhang I p. 120 pins the payload verbatim.
     *
     * The empty `<Zahlungen>` section (a bare trailing `^`) is the load-bearing part: any tender
     * here would assert a payment on an aborted Vorgang. The method has no production caller — it
     * is the sanctioned entry point for a future feature that needs `startTransaction` — so this
     * test is the only thing keeping the payload honest.
     */
    @Test
    fun `buildBelegabbruch emits the Anhang I p120 payload with an empty payment section`() {
        assertEquals("AVBelegabbruch^0.00_0.00_0.00_0.00_0.00^", ProcessDataBuilder.buildBelegabbruch())
    }

    /**
     * The signed bytes of [ProcessDataBuilder.buildBelegabbruch], as UTF-8 hex. Recorded on the entity build (step 5
     * S7 T7) before `buildBelegabbruch` moved onto `buildKassenbeleg(KassenbelegInput)`: the move must not change one
     * byte a TSE would sign.
     */
    @Test
    fun `belegabbruch bytes are unchanged`() {
        val hex = ProcessDataBuilder.buildBelegabbruch().toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        assertEquals(BELEGABBRUCH_UTF8_HEX, hex)
    }

    /** A Kassenbeleg goes only through `buildKassenbeleg(KassenbelegInput)`; `build` refuses the type loudly. */
    @Test
    fun `build refuses a Kassenbeleg`() {
        val error = assertFailsWith<IllegalArgumentException> { ProcessDataBuilder.build(processType = ProcessType.KASSENBELEG_V1) }
        assertTrue("buildKassenbeleg" in error.message.orEmpty(), error.message)
    }

    private companion object {
        /** `AVBelegabbruch^0.00_0.00_0.00_0.00_0.00^` in UTF-8, recorded before S7 T7. */
        const val BELEGABBRUCH_UTF8_HEX =
            "415642656c6567616262727563685e302e30305f302e30305f302e30305f302e30305f302e30305e"
    }
}
