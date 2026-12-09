package org.example.project.features.bill

import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.mapper.forSale
import org.example.project.features.bill.mapper.forStorno
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.SeededBillPayloadScenarios
import org.example.project.testutils.seed.sales.billRepositories
import org.example.project.utils.NonTaxableTipCarrier
import org.example.project.utils.builder.KassenbelegInput
import org.example.project.utils.builder.ProcessDataBuilder
import org.example.project.utils.toBigDecimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * The Kassenbeleg of a committed bill built from the records (`KassenbelegInput.forSale`/`forStorno` +
 * `buildKassenbeleg`, read back after the commit) is the bytes the route signed (built from the values in its own
 * transaction). Each bill of [SeededBillPayloadScenarios] is checked right after it is written: a sale before its
 * Storno refunds its payments.
 *
 * On TestDb (step 5 S4e): the third leg, the former entity build (`entitySaleKassenbeleg` and the Storno's own entity
 * build), is gone with the entities; the signed payloads it was equal to are pinned literally by
 * `BillSigningPayloadCharacterisationTest`.
 */
@Tag("testdb")
@DisplayName("Kassenbeleg from records == signed")
class BillKassenbelegParityTest {
    private val scenarios = SeededBillPayloadScenarios()

    @AfterEach
    fun reset() {
        BillNumberTracker.clearAll()
    }

    @Test
    fun `the two-rate OWNER sale in CHF and its Storno`() =
        scenarios.app { client, db ->
            try {
                val sale = scenarios.mixedSale(client)
                db.assertSaleParity(sale.billId, signed = 0)
                scenarios.storno(client, sale)
                db.assertStornoParity(sale.billId, signed = 1)
            } finally {
                scenarios.resetCurrency()
            }
        }

    @Test
    fun `the EMPLOYEE-tip sale and its Storno`() =
        scenarios.app { client, db ->
            val sale = scenarios.employeeTipSale(client)
            db.assertSaleParity(sale.billId, signed = 0)
            scenarios.storno(client, sale)
            db.assertStornoParity(sale.billId, signed = 1)
        }

    @Test
    fun `the voucher sale and its Storno`() =
        scenarios.app { client, db ->
            val sale = scenarios.voucherSale(client)
            db.assertSaleParity(sale.billId, signed = 0)
            scenarios.storno(client, sale)
            db.assertStornoParity(sale.billId, signed = 1)
        }

    @Test
    fun `the training sale and its Storno`() =
        scenarios.app { client, db ->
            val sale = scenarios.trainingSale(client)
            db.assertSaleParity(sale.billId, signed = 0)
            scenarios.storno(client, sale)
            db.assertStornoParity(sale.billId, signed = 1)
        }

    @Test
    fun `a rebook's Storno and Neubuchung`() =
        scenarios.app { client, db ->
            val sale = scenarios.cardSale(client)
            db.assertSaleParity(sale.billId, signed = 0)
            val rebooked = SeededBillPayloadScenarios.Sale(sale.closer, scenarios.rebookToCashWithTip(client, sale))
            db.assertStornoParity(sale.billId, signed = 1)
            db.assertSaleParity(rebooked.billId, signed = 2)
        }

    @Test
    fun `the five-fraction-digit sale`() =
        scenarios.app { client, db ->
            val sale = scenarios.fiveDigitSale(client)
            db.assertSaleParity(sale.billId, signed = 0)
        }

    /**
     * A bill closed before the 2026-09-16 change stored its EMPLOYEE tip as a 0 % VAT row, so its VAT rows already sum to
     * the paid amount and [NonTaxableTipCarrier] must add nothing. Rebuilt here by adding that row (through the row
     * builder: no repository writes a historic VAT row) to a fresh EMPLOYEE-tip sale; the tip then reaches the 5th slot
     * through the row, and the bytes equal the signed ones.
     */
    @Test
    fun `a pre-upgrade EMPLOYEE-tip sale whose tip is a 0 % VAT row`() =
        scenarios.app { client, db ->
            val sale = scenarios.employeeTipSale(client)
            db.seed.rows.insert(
                "bill_vat_detail",
                "bill_id" to sale.billId,
                "vat_id" to "C",
                "total_amount" to BigDecimal("1.50"),
                "net_amount" to BigDecimal("1.50"),
                "vat_amount" to BigDecimal.ZERO,
            )
            val repositories = db.seed.billRepositories()
            val recordCarrier =
                db.seed.read {
                    val record = repositories.bills.findRecord(sale.billId)!!
                    NonTaxableTipCarrier.outsideVatDetails(
                        tipRecipient = record.tipRecipient,
                        tips = record.tips.toBigDecimal(),
                        paidAmount = record.paidAmount.toBigDecimal(),
                        vatTotals = repositories.vatDetails.byBill(sale.billId).map { it.totalAmount.toBigDecimal() },
                    )
                }
            assertEquals(0, recordCarrier.signum(), "records: the tip is already a row")
            db.assertSaleParity(sale.billId, signed = 0)
        }

    @Test
    fun `two cash tenders in one currency`() =
        scenarios.app { client, db ->
            val sale = scenarios.twoCashTendersSale(client)
            db.assertSaleParity(sale.billId, signed = 0)
        }

    /** Sale [billId]: `buildKassenbeleg(forSale(records))` == the [signed]-th payload. */
    private fun TestDbScope.assertSaleParity(
        billId: Long,
        signed: Int,
    ) {
        val repositories = seed.billRepositories()
        val fromRecords =
            seed.read {
                ProcessDataBuilder.buildKassenbeleg(
                    KassenbelegInput.forSale(
                        bill = repositories.bills.findRecord(billId)!!,
                        vat = repositories.vatDetails.byBill(billId),
                        payments = repositories.payments.byBill(billId),
                    ),
                )
            }
        assertEquals(scenarios.signedProcessData()[signed], fromRecords, "bill $billId: records build the signed payload")
    }

    /** The Storno of [originalId]: `buildKassenbeleg(forStorno(records))` == the [signed]-th payload. */
    private fun TestDbScope.assertStornoParity(
        originalId: Long,
        signed: Int,
    ) {
        val repositories = seed.billRepositories()
        val reverseId = sql.long("SELECT id FROM bill WHERE deleted_bill_id = ?", originalId)
        val fromRecords =
            seed.read {
                ProcessDataBuilder.buildKassenbeleg(
                    KassenbelegInput.forStorno(
                        original = repositories.bills.findRecord(originalId)!!,
                        originalVatTotals = repositories.vatDetails.byBill(originalId).map { it.totalAmount.toBigDecimal() },
                        reverseVat = repositories.vatDetails.byBill(reverseId),
                        refunded = repositories.payments.refundsOf(listOf(reverseId)).getValue(reverseId),
                    ),
                )
            }
        assertEquals(scenarios.signedProcessData()[signed], fromRecords, "Storno of $originalId: records build the signed payload")
    }
}
