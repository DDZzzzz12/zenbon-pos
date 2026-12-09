package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.billsOf
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.dsfinvkPeriodOf
import org.example.project.testutils.seed.setSessionOwner
import org.example.project.testutils.seed.stornoOf
import org.example.project.testutils.seed.tableSession
import org.example.project.testutils.seed.zBonRecord
import org.example.project.testutils.testApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals

/**
 * Pins the DSFinV-K sign-flip fix for voucher redemption on a bill storno (H1).
 *
 * A sale paid with a voucher redemption (+10 item, -10 `MehrzweckgutscheinEinloesung`
 * redemption) that is fully storno'd must have its `lines.csv` redemption row AND its
 * `businesscases.csv` voucher GV_TYP aggregate net to zero across the original + reverse
 * Belege. Previously the reverse bill re-queried the original's (unnegated) redemption and
 * emitted/aggregated it a second time with the SAME negative sign, leaving the voucher
 * totals at -20 instead of 0 after a full storno.
 */
@Tag("testdb")
@DisplayName("DSFinV-K voucher redemption — storno sign flip (H1)")
class DsfinvkVoucherStornoTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }

    private val deviceId = "dsfinvk-voucher-storno-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    /** The hand-built test below owns its database; the service-driven one gets it from [testApp]. */
    private fun <T> withDatabase(block: () -> T): T {
        db = FiscalTestDb.open()
        try {
            return block()
        } finally {
            db.close()
        }
    }

    @Test
    fun `full storno of a voucher-redeemed sale nets redemption lines and businesscases to zero`() = withDatabase { handBuiltVoucherStorno() }

    private fun handBuiltVoucherStorno() =
        run {
            val admin = db.seed.admin()
            val shop = db.seed.shop()
            val vats = db.seed.defaultVatRates()
            val voucherType = db.seed.paymentType("Voucher", isCash = false, isVoucher = true)
            val tws = db.seed.tableSession("VST1")
            val category = db.seed.category("Voucher Storno Cat")
            val product = db.seed.createProduct(category.id, "Voucher Storno Product", "VST001")
            val now = currentTimeStamp()

            db.fiscal.terminal(
                deviceId = "unknown",
                clientId = "TERM-TEST",
                registeredAt = now,
                lastSeenAt = now,
            )

            val zBon =
                db.fiscal.zBon(
                    shopId = shop.shopId,
                    employeeId = admin.id,
                    startTime = now,
                    endTime = now,
                    cancelledAmount = BigDecimal.ZERO,
                    totalDiscounts = BigDecimal.ZERO,
                    totalPosRevenue = BigDecimal.ZERO,
                    adminTip = BigDecimal.ZERO,
                    openingBalance = BigDecimal.ZERO,
                    expenses = BigDecimal.ZERO,
                    cashRevenue = BigDecimal.ZERO,
                    closingBalance = BigDecimal.ZERO,
                    createdAt = now,
                    trainingRevenue = BigDecimal.ZERO,
                    trainingBillCount = 0,
                    refundAmount = BigDecimal.ZERO,
                    stornoBillCount = 0,
                    zbonNummer = 1L,
                )

            val session = tws.sessionId
            val vat19 = vats[0]

            // Sale: +10.00 item, fully paid by a -10.00 voucher redemption.
            val originalBill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = session,
                    billNumber = "VST-ORIG",
                    billAmount = BigDecimal("10.00"),
                    paidAmount = BigDecimal("10.00"),
                    tips = BigDecimal.ZERO,
                    startTime = now,
                    endTime = now,
                    zBonId = zBon,
                )
            val reverseBill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = session,
                    billNumber = "VST-REV",
                    billAmount = BigDecimal("-10.00"),
                    paidAmount = BigDecimal("-10.00"),
                    tips = BigDecimal.ZERO,
                    deletedBillId = originalBill,
                    startTime = now,
                    endTime = now,
                    zBonId = zBon,
                )

            val item =
                db.fiscal.orderItem(
                    sessionId = session,
                    productId = product.id,
                    billId = originalBill,
                    unitPrice = BigDecimal("10.00"),
                    finalPrice = BigDecimal("10.00"),
                    itemStatus = ItemStatus.PAID,
                    vatId = vat19,
                    takeAway = false,
                )

            val voucherPayment =
                db.fiscal.payment(
                    billId = originalBill,
                    paymentTypeId = voucherType.id,
                    amount = BigDecimal("10.00"),
                    currency = "EUR",
                    paymentStatus = PaymentStatus.REFUNDED,
                    paymentTime = now,
                    refundTime = now,
                    refundedBillId = reverseBill,
                )

            val voucher =
                db.fiscal.voucher(
                    orderItemId = item,
                    voucherNumber = "V-VST-1",
                    originalValue = BigDecimal("25.00"),
                    remainingValue = BigDecimal("15.00"),
                    createdAt = now,
                )
            db.fiscal.voucherRedeem(
                voucherId = voucher,
                paymentId = voucherPayment,
                redeemAmount = BigDecimal("10.00"),
                redeemedAt = now,
                voucherType = VoucherSourceType.INTERNAL,
                voucherNumber = "V-VST-1",
            )

            // --- lines.csv: redemption line must net to zero across original + reverse Beleg ---
            val lines =
                db.seed.dsfinvkPeriodOf(listOf(zBon)).let { period ->
                    service.generateLineItems(
                        period = period,
                        bills = period.billsOf(listOf(originalBill, reverseBill)),
                        zBons = period.zBons,
                        cashRegisterId = "SN-1",
                    )
                }

            val redemptionLines = lines.filter { it.gvTyp == DsfinvkExportDto.BusinessCaseTypes.MEHRZWECKGUTSCHEIN_EINLOESUNG }
            assertEquals(
                2,
                redemptionLines.size,
                "expected exactly one redemption line per Beleg (original + reverse), got: $redemptionLines",
            )

            val originalRedemptionLine = redemptionLines.single { it.bonId == "B-$originalBill" }
            val reverseRedemptionLine = redemptionLines.single { it.bonId == "B-$reverseBill" }
            assertEquals("-10.00", originalRedemptionLine.stkBr, "original Beleg redemption line must stay negative")
            assertEquals(
                "10.00",
                reverseRedemptionLine.stkBr,
                "storno reverse Beleg must emit a POSITIVE redemption line, not double-emit the original's negative",
            )

            val netRedemption = redemptionLines.sumOf { BigDecimal(it.stkBr) }
            assertEquals(
                0,
                netRedemption.compareTo(BigDecimal.ZERO),
                "redemption stkBr must net to zero across original+reverse; got $netRedemption from $redemptionLines",
            )

            // --- businesscases.csv: voucher GV_TYP aggregate must net to zero after full storno ---
            val businessCases =
                listOf(db.seed.zBonRecord(zBon)).let { zBons ->
                    service.generateBusinessCases(period = db.seed.dsfinvkPeriodOf(zBons.map { it.id }), zBons = zBons, cashRegisterId = "SN-1")
                }
            val voucherAggregateRows = businessCases.filter { it.gvTyp == DsfinvkExportDto.BusinessCaseTypes.MEHRZWECKGUTSCHEIN_EINLOESUNG }
            val netVoucherBrutto = voucherAggregateRows.sumOf { BigDecimal(it.zUmsBrutto) }
            val netVoucherNetto = voucherAggregateRows.sumOf { BigDecimal(it.zUmsNetto) }
            assertEquals(
                0,
                netVoucherBrutto.compareTo(BigDecimal.ZERO),
                "voucher GV_TYP brutto must net to zero after full storno; got $netVoucherBrutto from $voucherAggregateRows",
            )
            assertEquals(
                0,
                netVoucherNetto.compareTo(BigDecimal.ZERO),
                "voucher GV_TYP netto must net to zero after full storno; got $netVoucherNetto from $voucherAggregateRows",
            )
        }

    /**
     * An ORDINARY voucher storno through the REAL service: a 50,00 € @19 % sale fully paid by one
     * voucher (`createBill`), then `deleteBill`. The reverse Beleg refunds the voucher tender and
     * `deleteBill` stamps the redemption `reversedByBill` = the reverse bill ITSELF — branch (b) of
     * `redemptionsForBeleg`. The reverse Beleg's header nets goods −50 against the refunded voucher
     * +50, so the POSITIVE redemption line and its key-5 `lines_vat` mirror are required for
     * Σ lines == UMS_BRUTTO.
     */
    @Test
    fun `ordinary voucher storno still emits its positive redemption line`() = withDatabase { ordinaryVoucherStorno() }

    private fun ordinaryVoucherStorno() {
        var reverseId = 0L
        testApp(
            engine = { db.engine },
            setupData = { reverseId = voucherSaleThenStorno() },
        ) { _ ->
            val zip =
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            val bon = "B-$reverseId"

            val kopf = readRows(zip, "transactions.csv").single { it["BON_ID"] == bon }
            assertEquals("0,00", kopf["UMS_BRUTTO"], "reverse Beleg nets goods -50 against the refunded voucher +50")

            val lines = readRows(zip, "lines.csv").filter { it["BON_ID"] == bon }
            val redemptions = lines.filter { it["GV_TYP"] == DsfinvkExportDto.BusinessCaseTypes.MEHRZWECKGUTSCHEIN_EINLOESUNG }
            assertEquals(1, redemptions.size, "the reverse Beleg keeps exactly one redemption line, got $lines")
            assertEquals("50,00", redemptions.single()["STK_BR"], "and it is POSITIVE (reversing the original's -50)")

            val lv = readRows(zip, "lines_vat.csv").filter { it["BON_ID"] == bon }
            assertEquals(1, lv.count { it["UST_SCHLUESSEL"] == "5" }, "its key-5 lines_vat mirror stays, got $lv")
        }
    }

    /** createBill (50,00 € voucher tender) → deleteBill, then attributes both Belege to one closing. */
    private fun voucherSaleThenStorno(): Long {
        val admin = db.seed.admin(employeeNumber = "DVS_ADM", username = "dvs_adm")
        val shop = db.seed.shop()
        val vat19 = db.seed.defaultVatRates().first()
        val voucherTender = db.seed.paymentType("Voucher_DVS", isCash = false, isVoucher = true)
        val tws = db.seed.tableSession("DVS")
        val category = db.seed.category("DVS Cat")
        val product = db.seed.createProduct(category.id, "DVS Product", "DVS_P", BigDecimal("50.0000"))
        SeededTippedDay.fiscalTerminal(db.seed, deviceId, "TERM-DVS")

        val itemId =
            run {
                val session = tws.sessionId
                db.seed.setSessionOwner(session, admin.id)
                db.fiscal.orderItem(
                    sessionId = session,
                    productId = product.id,
                    unitPrice = BigDecimal("50.00"),
                    finalPrice = BigDecimal("50.00"),
                    itemStatus = ItemStatus.OPEN,
                    vatId = vat19,
                    discount = BigDecimal.ONE,
                    customPrice = false,
                    takeAway = false,
                    transferred = false,
                    sideNotes = null,
                )
            }

        val billService = GlobalContext.get().get<BillService>()
        val billId =
            runBlocking {
                billService
                    .createBill(
                        employeeId = admin.id.toString(),
                        deviceId = deviceId,
                        request =
                            BillDto.CreateBillRequestDto(
                                tableSessionId = tws.sessionId,
                                orderItems = listOf(itemId),
                                billAmount = "50.00",
                                tips = "0.00",
                                payments = listOf(PaymentDto.PaymentRequest(amount = "50.00", paymentTypeId = voucherTender.id)),
                                voucherRedeem =
                                    listOf(
                                        VoucherDto.RedeemVoucherRequestDto(
                                            voucherNumber = "EXT-DVS-1",
                                            redeemedAmount = "50.00",
                                            voucherSource = VoucherSourceType.EXTERNAL,
                                        ),
                                    ),
                            ),
                    ).billId
            }
        runBlocking { billService.deleteBill(admin.id.toString(), deviceId, billId.toString(), "voucher storno") }

        val reverse = db.seed.stornoOf(billId)
        val reversedBy =
            db.sql.longs(
                "SELECT r.reversed_by_bill_id FROM payment p LEFT JOIN voucher_redeem r ON r.payment_id = p.id WHERE p.bill_id = ?",
                billId,
            )
        assertEquals(listOf(reverse), reversedBy, "deleteBill stamps the reverse bill itself")
        // deleteBill refuses a closed day, so the closing is attached afterwards.
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
        db.sql.longs("SELECT id FROM bill ORDER BY id").forEach { db.fiscal.updateBill(it, "zbon_id" to zBon) }
        return reverse
    }

    private fun splitCsvLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> {
                    cur.append('"')
                    i++
                }
                c == '"' -> inQuotes = !inQuotes
                c == ';' && !inQuotes -> {
                    out.add(cur.toString())
                    cur.clear()
                }
                else -> cur.append(c)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }

    private fun readRows(
        zip: ByteArray,
        name: String,
    ): List<Map<String, String>> {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.substringAfterLast('/') == name) {
                    val lines =
                        zis
                            .readBytes()
                            .decodeToString()
                            .split("\r\n")
                            .filter { it.isNotBlank() }
                    if (lines.size < 2) return emptyList()
                    val header = splitCsvLine(lines.first())
                    return lines.drop(1).map { header.zip(splitCsvLine(it)).toMap() }
                }
                entry = zis.nextEntry
            }
        }
        error("$name not found in export zip")
    }
}
