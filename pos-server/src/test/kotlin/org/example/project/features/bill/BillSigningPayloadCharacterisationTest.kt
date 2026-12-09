package org.example.project.features.bill

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.testutils.seed.sales.SeededBillPayloadScenarios
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * What the bill routes hand the TSE: the exact Kassenbeleg-V1 `processData` of a sale, its Storno and a
 * Zahlartwechsel, and the response each route returns (ids, numbers and timestamps masked). The literals
 * were captured on the entity-based bill path (da8dbfb3e) and must never change.
 *
 * The cases ([SeededBillPayloadScenarios]; DSFinV-K Anhang I p. 120): two VAT rates with an item promotion, a bill-wide
 * percentage promotion, an OWNER tip and a foreign-currency (CHF) tender; an EMPLOYEE tip; a voucher redemption; a
 * training sale; the Storno of each; a rebook; two cash tenders in one currency, accumulated into one entry; and a cash
 * payment and tip with five fraction digits. The bill stores those at the column scale (4), and the payload is built
 * from the stored values: it signs 10.01 (and a 0.01 tip), not the 10.00 that truncating the request's 10.00999 would
 * give. A bill mixing EUR and a foreign currency is not covered: `createBill` stamps every payment with the shop's one
 * currency, so the route cannot produce it.
 *
 * The real services and routes run on TestDb (step 5 S4e); only the sale signing is replaced, by a recorder that answers
 * every attempt unsigned (DISABLED, not queued), so no TSE is involved.
 */
@Tag("testdb")
@DisplayName("Bill routes sign today's Kassenbeleg-V1 payload (characterisation)")
class BillSigningPayloadCharacterisationTest {
    private val scenarios = SeededBillPayloadScenarios()

    @AfterEach
    fun reset() {
        BillNumberTracker.clearAll()
    }

    @Test
    fun `a two-rate OWNER sale with promotions in CHF signs today's payload`() =
        scenarios.app { client, _ ->
            try {
                val sale = scenarios.mixedSale(client)
                assertEquals(listOf(MIXED_SALE), scenarios.signedProcessData())
                assertEquals(MIXED_SALE_RESPONSE, masked(sale.response))
            } finally {
                scenarios.resetCurrency()
            }
        }

    @Test
    fun `the Storno of the two-rate OWNER sale signs today's payload`() =
        scenarios.app { client, _ ->
            try {
                val sale = scenarios.mixedSale(client)
                assertEquals(STORNO_RESPONSE, scenarios.storno(client, sale))
                assertEquals(listOf(MIXED_SALE, MIXED_STORNO), scenarios.signedProcessData())
            } finally {
                scenarios.resetCurrency()
            }
        }

    @Test
    fun `an EMPLOYEE-tip sale signs today's payload`() =
        scenarios.app { client, _ ->
            val sale = scenarios.employeeTipSale(client)
            assertEquals(listOf(EMPLOYEE_TIP_SALE), scenarios.signedProcessData())
            assertEquals(EMPLOYEE_TIP_SALE_RESPONSE, masked(sale.response))
        }

    @Test
    fun `the Storno of an EMPLOYEE-tip sale signs today's payload`() =
        scenarios.app { client, _ ->
            val sale = scenarios.employeeTipSale(client)
            assertEquals(STORNO_RESPONSE, scenarios.storno(client, sale))
            assertEquals(listOf(EMPLOYEE_TIP_SALE, EMPLOYEE_TIP_STORNO), scenarios.signedProcessData())
        }

    @Test
    fun `a voucher-redeeming sale signs today's payload`() =
        scenarios.app { client, _ ->
            val sale = scenarios.voucherSale(client)
            assertEquals(listOf(VOUCHER_SALE), scenarios.signedProcessData())
            assertEquals(VOUCHER_SALE_RESPONSE, masked(sale.response))
        }

    @Test
    fun `the Storno of a voucher-redeeming sale signs today's payload`() =
        scenarios.app { client, _ ->
            val sale = scenarios.voucherSale(client)
            assertEquals(STORNO_RESPONSE, scenarios.storno(client, sale))
            assertEquals(listOf(VOUCHER_SALE, VOUCHER_STORNO), scenarios.signedProcessData())
        }

    @Test
    fun `a training sale and its Storno sign today's payloads`() =
        scenarios.app { client, _ ->
            val sale = scenarios.trainingSale(client)
            assertEquals(STORNO_RESPONSE, scenarios.storno(client, sale))
            assertEquals(listOf(TRAINING_SALE, TRAINING_STORNO), scenarios.signedProcessData())
            assertEquals(TRAINING_SALE_RESPONSE, masked(sale.response))
        }

    @Test
    fun `a rebook from card to cash with a new tip signs today's Storno and Neubuchung`() =
        scenarios.app { client, _ ->
            val sale = scenarios.cardSale(client)
            val rebooked = scenarios.rebookToCashWithTip(client, sale)
            assertEquals(listOf(REBOOK_SALE, REBOOK_STORNO, REBOOK_NEW), scenarios.signedProcessData())
            assertEquals(REBOOK_RESPONSE, masked(rebooked))
        }

    @Test
    fun `a cash payment and tip with five fraction digits sign their column-scale values`() =
        scenarios.app { client, _ ->
            val sale = scenarios.fiveDigitSale(client)
            assertEquals(listOf(FIVE_DIGIT_SALE), scenarios.signedProcessData())
            assertEquals(FIVE_DIGIT_SALE_RESPONSE, masked(sale.response))
        }

    @Test
    fun `two cash tenders in one currency sign one accumulated Bar entry`() =
        scenarios.app { client, _ ->
            scenarios.twoCashTendersSale(client)
            assertEquals(listOf(TWO_CASH_TENDERS_SALE), scenarios.signedProcessData())
        }

    /**
     * [response] as compact JSON with every id, number and timestamp replaced by `"*"` (a null stays null): keys `id`,
     * `*Id`, `*Ids`, `billNumber`, `orderNumber` and every key naming a time or date.
     */
    private fun masked(response: JsonObject): String = mask(response).toString()

    private fun mask(element: JsonElement): JsonElement =
        when (element) {
            is JsonObject -> JsonObject(element.mapValues { (key, value) -> if (volatile(key)) maskValue(value) else mask(value) })
            is JsonArray -> JsonArray(element.map(::mask))
            else -> element
        }

    /** A volatile scalar becomes `"*"` (null stays null); a list of them is masked element by element. */
    private fun maskValue(value: JsonElement): JsonElement =
        when (value) {
            is JsonNull -> value
            is JsonPrimitive -> MASK
            is JsonArray -> JsonArray(value.map(::maskValue))
            is JsonObject -> mask(value)
        }

    private fun volatile(key: String): Boolean =
        key == "id" ||
            key.endsWith("Id") ||
            key.endsWith("Ids") ||
            key in NUMBER_KEYS ||
            listOf("time", "Time", "date", "Date", "At").any { key.contains(it) }

    private companion object {
        val MASK = JsonPrimitive("*")
        val NUMBER_KEYS = setOf("billNumber", "orderNumber")

        const val STORNO_RESPONSE = "Bill deleted successfully"

        const val TWO_CASH_TENDERS_SALE = "Beleg^30.00_0.00_0.00_0.00_0.00^30.00:Bar"

        const val MIXED_SALE = "Beleg^18.35_10.91_0.00_0.00_0.00^20.00:Bar:CHF_9.26:Unbar:CHF"
        const val MIXED_STORNO = "Beleg^-18.35_-10.91_0.00_0.00_0.00^-20.00:Bar:CHF_-9.26:Unbar:CHF"
        const val MIXED_SALE_RESPONSE =
            """{"billId":"*","employeeId":"*","employeeNumber":"BSC_AMIX","tipRecipient":"OWNER","tableSessionId":"*",""" +
                """"tableNumber":"BSC_MIX","billNumber":"*","billAmount":"30.70","discountAmount":"0.00",""" +
                """"promotionAmount":"3.44","promotions":[{"id":"*","promotionId":"*","promotionName":"10 % on BSC_MIX 0",""" +
                """"orderItemId":"*","deductedAmount":"2.00","appliedBy":"BSC_AMIX","appliedAt":"*"},{"id":"*","promotionId":"*",""" +
                """"promotionName":"5 % off the bill","orderItemId":null,"deductedAmount":"1.44","appliedBy":"BSC_AMIX",""" +
                """"appliedAt":"*"}],"paidAmount":"29.26","tips":"2.00","startTime":"*","endTime":"*","deletedBillId":null,""" +
                """"deletingReason":null,"voucherRedeem":[],"tseTransactionId":null,"tseQrCodeContent":null,""" +
                """"tseReceiptData":null,"tseSigningNote":null,"vatDetails":[{"id":"*","vatId":"*","vatRate":0.19,""" +
                """"vatAmount":"2.93","netAmount":"15.42","totalAmount":"18.35"},{"id":"*","vatId":"*","vatRate":0.07,""" +
                """"vatAmount":"0.71","netAmount":"10.20","totalAmount":"10.91"}],"orderItems":[{"orderItemIds":["*"],""" +
                """"ordersId":[],"product":{"productId":"*","productNumber":"BSC_BSC_MIX_0","productName":"BSC BSC_MIX 0",""" +
                """"en":null,"ch":null,"productType":"FOOD"},"unitPrice":"20.00","finalPrice":"20.00",""" +
                """"chargedUnitPrice":"20.0000","itemStatus":"PAID","vatClass":"A","vatRate":"0.19","customPrice":false,""" +
                """"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,""" +
                """"extras":null},{"orderItemIds":["*"],"ordersId":[],"product":{"productId":"*","productNumber":"BSC_BSC_MIX_1",""" +
                """"productName":"BSC BSC_MIX 1","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"10.70",""" +
                """"finalPrice":"10.70","chargedUnitPrice":"10.7000","itemStatus":"PAID","vatClass":"B","vatRate":"0.07",""" +
                """"customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,""" +
                """"extras":null}],"payments":[{"id":"*","amount":"20.00","paymentTypeId":"*","paymentTypeName":"Bar MIX",""" +
                """"paymentTypeEN":null,"paymentTypeCH":null,"billId":"*","createdAt":"*","paymentStatus":"COMPLETED",""" +
                """"createsReceivable":false},{"id":"*","amount":"9.26","paymentTypeId":"*","paymentTypeName":"EC MIX",""" +
                """"paymentTypeEN":null,"paymentTypeCH":null,"billId":"*","createdAt":"*","paymentStatus":"COMPLETED",""" +
                """"createsReceivable":false}],"isRebookable":true,"stornoReason":null,"isDeletable":true,""" +
                """"firstOrderTseStartTime":null,"salesInvoiceId":null,"salesInvoiceNumber":null,"salesInvoiceOpenAmount":null,""" +
                """"relations":{"kind":"SALE","isCancelled":false,"reversesBill":null,"reversedBy":null,"rebooksBill":null,""" +
                """"rebookedBy":null,"clearsBill":null,"stornoReason":null,"rebilledFromBills":[],"rebillIsPartial":false},""" +
                """"isTraining":false}"""
        const val EMPLOYEE_TIP_SALE = "Beleg^15.00_4.50_0.00_0.00_1.50^21.00:Bar"
        const val EMPLOYEE_TIP_STORNO = "Beleg^-15.00_-4.50_0.00_0.00_-1.50^-21.00:Bar"
        const val EMPLOYEE_TIP_SALE_RESPONSE =
            """{"billId":"*","employeeId":"*","employeeNumber":"BSC_MEMP","tipRecipient":"EMPLOYEE","tableSessionId":"*",""" +
                """"tableNumber":"BSC_EMP","billNumber":"*","billAmount":"19.50","discountAmount":"0.00",""" +
                """"promotionAmount":"0.00","promotions":[],"paidAmount":"21.00","tips":"1.50","startTime":"*","endTime":"*",""" +
                """"deletedBillId":null,"deletingReason":null,"voucherRedeem":[],"tseTransactionId":null,"tseQrCodeContent":null,""" +
                """"tseReceiptData":null,"tseSigningNote":null,"vatDetails":[{"id":"*","vatId":"*","vatRate":0.19,""" +
                """"vatAmount":"2.39","netAmount":"12.61","totalAmount":"15.00"},{"id":"*","vatId":"*","vatRate":0.07,""" +
                """"vatAmount":"0.29","netAmount":"4.21","totalAmount":"4.50"}],"orderItems":[{"orderItemIds":["*"],""" +
                """"ordersId":[],"product":{"productId":"*","productNumber":"BSC_BSC_EMP_0","productName":"BSC BSC_EMP 0",""" +
                """"en":null,"ch":null,"productType":"FOOD"},"unitPrice":"15.00","finalPrice":"15.00",""" +
                """"chargedUnitPrice":"15.0000","itemStatus":"PAID","vatClass":"A","vatRate":"0.19","customPrice":false,""" +
                """"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,""" +
                """"extras":null},{"orderItemIds":["*"],"ordersId":[],"product":{"productId":"*","productNumber":"BSC_BSC_EMP_1",""" +
                """"productName":"BSC BSC_EMP 1","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.50",""" +
                """"finalPrice":"4.50","chargedUnitPrice":"4.5000","itemStatus":"PAID","vatClass":"B","vatRate":"0.07",""" +
                """"customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,""" +
                """"extras":null}],"payments":[{"id":"*","amount":"21.00","paymentTypeId":"*","paymentTypeName":"Bar EMP",""" +
                """"paymentTypeEN":null,"paymentTypeCH":null,"billId":"*","createdAt":"*","paymentStatus":"COMPLETED",""" +
                """"createsReceivable":false}],"isRebookable":true,"stornoReason":null,"isDeletable":true,""" +
                """"firstOrderTseStartTime":null,"salesInvoiceId":null,"salesInvoiceNumber":null,"salesInvoiceOpenAmount":null,""" +
                """"relations":{"kind":"SALE","isCancelled":false,"reversesBill":null,"reversedBy":null,"rebooksBill":null,""" +
                """"rebookedBy":null,"clearsBill":null,"stornoReason":null,"rebilledFromBills":[],"rebillIsPartial":false},""" +
                """"isTraining":false}"""
        const val VOUCHER_SALE = "Beleg^25.00_0.00_0.00_0.00_-10.00^15.00:Bar"
        const val VOUCHER_STORNO = "Beleg^-25.00_0.00_0.00_0.00_10.00^-15.00:Bar"
        const val VOUCHER_SALE_RESPONSE =
            """{"billId":"*","employeeId":"*","employeeNumber":"BSC_MVOU","tipRecipient":"EMPLOYEE","tableSessionId":"*",""" +
                """"tableNumber":"BSC_VOU","billNumber":"*","billAmount":"25.00","discountAmount":"0.00",""" +
                """"promotionAmount":"0.00","promotions":[],"paidAmount":"25.00","tips":"0.00","startTime":"*","endTime":"*",""" +
                """"deletedBillId":null,"deletingReason":null,"voucherRedeem":[{"id":"*","voucherNumber":"EXT-BSC-1",""" +
                """"voucherSource":"EXTERNAL","redeemedAmount":"10.00","remainingValue":"null","redeemedAt":"*","billId":"*",""" +
                """"paymentId":"*"}],"tseTransactionId":null,"tseQrCodeContent":null,"tseReceiptData":null,"tseSigningNote":null,""" +
                """"vatDetails":[{"id":"*","vatId":"*","vatRate":0.19,"vatAmount":"3.99","netAmount":"21.01",""" +
                """"totalAmount":"25.00"}],"orderItems":[{"orderItemIds":["*"],"ordersId":[],"product":{"productId":"*",""" +
                """"productNumber":"BSC_BSC_VOU_0","productName":"BSC BSC_VOU 0","en":null,"ch":null,"productType":"FOOD"},""" +
                """"unitPrice":"25.00","finalPrice":"25.00","chargedUnitPrice":"25.0000","itemStatus":"PAID","vatClass":"A",""" +
                """"vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,""" +
                """"quantity":1,"extras":null}],"payments":[{"id":"*","amount":"10.00","paymentTypeId":"*",""" +
                """"paymentTypeName":"Gutschein VOU","paymentTypeEN":null,"paymentTypeCH":null,"billId":"*","createdAt":"*",""" +
                """"paymentStatus":"COMPLETED","createsReceivable":false},{"id":"*","amount":"15.00","paymentTypeId":"*",""" +
                """"paymentTypeName":"Bar VOU","paymentTypeEN":null,"paymentTypeCH":null,"billId":"*","createdAt":"*",""" +
                """"paymentStatus":"COMPLETED","createsReceivable":false}],"isRebookable":true,"stornoReason":null,""" +
                """"isDeletable":true,"firstOrderTseStartTime":null,"salesInvoiceId":null,"salesInvoiceNumber":null,""" +
                """"salesInvoiceOpenAmount":null,"relations":{"kind":"SALE","isCancelled":false,"reversesBill":null,""" +
                """"reversedBy":null,"rebooksBill":null,"rebookedBy":null,"clearsBill":null,"stornoReason":null,""" +
                """"rebilledFromBills":[],"rebillIsPartial":false},"isTraining":false}"""
        const val TRAINING_SALE = "AVTraining^0.00_12.00_0.00_0.00_0.00^12.00:Unbar"
        const val TRAINING_STORNO = "AVTraining^0.00_-12.00_0.00_0.00_0.00^-12.00:Unbar"
        const val TRAINING_SALE_RESPONSE =
            """{"billId":"*","employeeId":"*","employeeNumber":"BSC_MTRN","tipRecipient":"EMPLOYEE","tableSessionId":"*",""" +
                """"tableNumber":"BSC_TRN","billNumber":"*","billAmount":"12.00","discountAmount":"0.00",""" +
                """"promotionAmount":"0.00","promotions":[],"paidAmount":"12.00","tips":"0.00","startTime":"*","endTime":"*",""" +
                """"deletedBillId":null,"deletingReason":null,"voucherRedeem":[],"tseTransactionId":null,"tseQrCodeContent":null,""" +
                """"tseReceiptData":null,"tseSigningNote":null,"vatDetails":[{"id":"*","vatId":"*","vatRate":0.07,""" +
                """"vatAmount":"0.79","netAmount":"11.21","totalAmount":"12.00"}],"orderItems":[{"orderItemIds":["*"],""" +
                """"ordersId":[],"product":{"productId":"*","productNumber":"BSC_BSC_TRN_0","productName":"BSC BSC_TRN 0",""" +
                """"en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.00","finalPrice":"12.00",""" +
                """"chargedUnitPrice":"12.0000","itemStatus":"PAID","vatClass":"B","vatRate":"0.07","customPrice":false,""" +
                """"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}],""" +
                """"payments":[{"id":"*","amount":"12.00","paymentTypeId":"*","paymentTypeName":"EC TRN","paymentTypeEN":null,""" +
                """"paymentTypeCH":null,"billId":"*","createdAt":"*","paymentStatus":"COMPLETED","createsReceivable":false}],""" +
                """"isRebookable":true,"stornoReason":null,"isDeletable":true,"firstOrderTseStartTime":null,""" +
                """"salesInvoiceId":null,"salesInvoiceNumber":null,"salesInvoiceOpenAmount":null,"relations":{"kind":"SALE",""" +
                """"isCancelled":false,"reversesBill":null,"reversedBy":null,"rebooksBill":null,"rebookedBy":null,""" +
                """"clearsBill":null,"stornoReason":null,"rebilledFromBills":[],"rebillIsPartial":false},"isTraining":true}"""
        const val REBOOK_SALE = "Beleg^23.00_0.00_0.00_0.00_0.00^23.00:Unbar"
        const val REBOOK_STORNO = "Beleg^-23.00_0.00_0.00_0.00_0.00^-23.00:Unbar"
        const val REBOOK_NEW = "Beleg^23.00_0.00_0.00_0.00_1.50^24.50:Bar"
        const val REBOOK_RESPONSE =
            """{"billId":"*","employeeId":"*","employeeNumber":"BSC_MREB","tipRecipient":"EMPLOYEE","tableSessionId":"*",""" +
                """"tableNumber":"BSC_REB","billNumber":"*","billAmount":"23.00","discountAmount":"0.00",""" +
                """"promotionAmount":"0.00","promotions":[],"paidAmount":"24.50","tips":"1.50","startTime":"*","endTime":"*",""" +
                """"deletedBillId":null,"deletingReason":null,"voucherRedeem":[],"tseTransactionId":null,"tseQrCodeContent":null,""" +
                """"tseReceiptData":null,"tseSigningNote":null,"vatDetails":[{"id":"*","vatId":"*","vatRate":0.19,""" +
                """"vatAmount":"3.67","netAmount":"19.33","totalAmount":"23.00"}],"orderItems":[{"orderItemIds":["*"],""" +
                """"ordersId":[],"product":{"productId":"*","productNumber":"BSC_BSC_REB_0","productName":"BSC BSC_REB 0",""" +
                """"en":null,"ch":null,"productType":"FOOD"},"unitPrice":"23.00","finalPrice":"23.00",""" +
                """"chargedUnitPrice":"23.0000","itemStatus":"PAID","vatClass":"A","vatRate":"0.19","customPrice":false,""" +
                """"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}],""" +
                """"payments":[{"id":"*","amount":"24.50","paymentTypeId":"*","paymentTypeName":"Bar REB","paymentTypeEN":null,""" +
                """"paymentTypeCH":null,"billId":"*","createdAt":"*","paymentStatus":"COMPLETED","createsReceivable":false}],""" +
                """"isRebookable":true,"stornoReason":null,"isDeletable":true,"firstOrderTseStartTime":null,""" +
                """"salesInvoiceId":null,"salesInvoiceNumber":null,"salesInvoiceOpenAmount":null,"relations":{"kind":"REBOOKING",""" +
                """"isCancelled":false,"reversesBill":null,"reversedBy":null,"rebooksBill":{"billId":"*","billNumber":"*"},""" +
                """"rebookedBy":null,"clearsBill":null,"stornoReason":null,"rebilledFromBills":[],"rebillIsPartial":false},""" +
                """"isTraining":false}"""
        const val FIVE_DIGIT_SALE = "Beleg^10.00_0.00_0.00_0.00_0.01^10.01:Bar"
        const val FIVE_DIGIT_SALE_RESPONSE =
            """{"billId":"*","employeeId":"*","employeeNumber":"BSC_MFIV","tipRecipient":"EMPLOYEE","tableSessionId":"*",""" +
                """"tableNumber":"BSC_FIV","billNumber":"*","billAmount":"10.00","discountAmount":"0.00",""" +
                """"promotionAmount":"0.00","promotions":[],"paidAmount":"10.01","tips":"0.01","startTime":"*","endTime":"*",""" +
                """"deletedBillId":null,"deletingReason":null,"voucherRedeem":[],"tseTransactionId":null,"tseQrCodeContent":null,""" +
                """"tseReceiptData":null,"tseSigningNote":null,"vatDetails":[{"id":"*","vatId":"*","vatRate":0.19,""" +
                """"vatAmount":"1.60","netAmount":"8.40","totalAmount":"10.00"}],"orderItems":[{"orderItemIds":["*"],""" +
                """"ordersId":[],"product":{"productId":"*","productNumber":"BSC_BSC_FIV_0","productName":"BSC BSC_FIV 0",""" +
                """"en":null,"ch":null,"productType":"FOOD"},"unitPrice":"10.00","finalPrice":"10.00",""" +
                """"chargedUnitPrice":"10.0000","itemStatus":"PAID","vatClass":"A","vatRate":"0.19","customPrice":false,""" +
                """"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}],""" +
                """"payments":[{"id":"*","amount":"10.01","paymentTypeId":"*","paymentTypeName":"Bar FIV","paymentTypeEN":null,""" +
                """"paymentTypeCH":null,"billId":"*","createdAt":"*","paymentStatus":"COMPLETED","createsReceivable":false}],""" +
                """"isRebookable":true,"stornoReason":null,"isDeletable":true,"firstOrderTseStartTime":null,""" +
                """"salesInvoiceId":null,"salesInvoiceNumber":null,"salesInvoiceOpenAmount":null,"relations":{"kind":"SALE",""" +
                """"isCancelled":false,"reversesBill":null,"reversedBy":null,"rebooksBill":null,"rebookedBy":null,""" +
                """"clearsBill":null,"stornoReason":null,"rebilledFromBills":[],"rebillIsPartial":false},"isTraining":false}"""
    }
}
