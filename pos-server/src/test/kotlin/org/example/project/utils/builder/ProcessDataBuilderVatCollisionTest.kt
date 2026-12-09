package org.example.project.utils.builder

import org.example.project.features.bill.mapper.forSale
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

/**
 * Pins the ProcessDataBuilder brutto-accumulation fix (H3c follow-up).
 *
 * `buildBillProcessData` groups `BillVatDetail` rows into the 5 signed brutto slots by VAT rate.
 * It previously ASSIGNED the slot (`vatMap[key] = formatDecimal(it.totalAmount)`), so two rows
 * sharing a rate — e.g. a 0%-rated ITEM group AND a non-taxable employee tip, both on the 0% slot —
 * collided last-write-wins, silently dropping one row from the SIGNED brutto and unbalancing the
 * Kassenbeleg (Σ Umsatz ≠ Σ Zahlung). The fix accumulates rows into their slot.
 *
 * On TestDb since step 5 S4j: the rows are written as rows (a chosen bill with two 0 % VAT rows, which no service
 * writes) and the Beleg is built the way production builds it, `buildKassenbeleg(KassenbelegInput.forSale(records))`,
 * instead of through the entity overload of `ProcessDataBuilder.build`, which no main code calls with VAT rows.
 */
@Tag("testdb")
@DisplayName("ProcessDataBuilder — brutto slot accumulation (H3c)")
class ProcessDataBuilderVatCollisionTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    /** Sums the 5 brutto slots and the payment tenders of a Kassenbeleg-V1 processData string. */
    private data class Parsed(
        val vatSlots: List<BigDecimal>,
        val paymentTotal: BigDecimal,
    ) {
        val vatTotal: BigDecimal get() = vatSlots.fold(BigDecimal.ZERO) { acc, v -> acc + v }
    }

    private fun parse(processData: String): Parsed {
        val parts = processData.split("^")
        val vatSlots = parts[1].split("_").map { BigDecimal(it) }
        val paymentTotal =
            parts[2]
                .split("_")
                .fold(BigDecimal.ZERO) { acc, t -> acc + BigDecimal(t.substringBefore(":")) }
        return Parsed(vatSlots, paymentTotal)
    }

    @Test
    fun `two 0pct rows (item + tip) accumulate into the 0pct slot instead of colliding`() {
        val seed = db.seed
        val admin = seed.admin()
        val tws = seed.tableWithSession("PDBVC1")
        val now = currentTimeStamp()

        // A 0% ("Nicht steuerbar") VAT rate shared by BOTH a 0%-rated item and the employee tip.
        val vat0 = seed.vat("C", "Zero", "0.0000")
        val cash = seed.paymentType(name = "PDBVC-Cash", isCash = true)

        // Item 10.00 @0% + a 3.00 non-taxable employee tip -> paid 13.00. BOTH BillVatDetail
        // rows carry the 0% rate, so they must SUM in the 0% slot (=13.00), not overwrite.
        val bill =
            seed.billRow(
                employeeId = admin.id,
                sessionId = tws.sessionId,
                billNumber = "PDBVC-A",
                billAmount = "10.00",
                paidAmount = "13.00",
                tips = "3.00",
                startTime = now,
            )
        // 0%-rated item group row, then the non-taxable employee-tip row (also 0%).
        for (amount in listOf("10.00", "3.00")) {
            seed.rows.insert(
                "bill_vat_detail",
                "bill_id" to bill,
                "vat_id" to vat0,
                "total_amount" to BigDecimal(amount),
                "net_amount" to BigDecimal(amount),
                "vat_amount" to BigDecimal.ZERO,
            )
        }
        seed.paymentRow(billId = bill, paymentTypeId = cash.id, amount = "13.00", paymentTime = now)

        val repositories = seed.billRepositories()
        val processData =
            seed.read {
                ProcessDataBuilder.buildKassenbeleg(
                    KassenbelegInput.forSale(
                        repositories.bills.findRecord(bill)!!,
                        repositories.vatDetails.byBill(bill),
                        repositories.payments.byBill(bill),
                    ),
                )
            }

        val parsed = parse(processData)
        // The 0% slot (5th) must hold the SUM of both rows, not just the last one.
        assertEquals(
            0,
            parsed.vatSlots[4].compareTo(BigDecimal("13.00")),
            "0% slot must accumulate 10.00 item + 3.00 tip = 13.00; slots=${parsed.vatSlots}",
        )
        // And the signed Beleg must balance.
        assertEquals(
            0,
            parsed.vatTotal.compareTo(parsed.paymentTotal),
            "Σ Umsatz (${parsed.vatTotal}) must equal Σ Zahlung (${parsed.paymentTotal})",
        )
        assertEquals(
            0,
            parsed.paymentTotal.compareTo(BigDecimal("13.00")),
            "sanity: payment total is 13.00; got ${parsed.paymentTotal}",
        )
    }
}
