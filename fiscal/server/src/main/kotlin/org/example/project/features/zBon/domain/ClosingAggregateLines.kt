package org.example.project.features.zBon.domain

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.error.PosErrorCode
import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.features.zBon.data.service.ZBonPfandAggregator
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.toPercentage
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

/**
 * The lines of a closing's aggregate `CASH_SALE` entry, the ONE definition: the closing builds them from the tax groups
 * it inserted (read back in id order), and the closing's forecast of its Eigenbelege from the same groups in memory, in
 * the same first-encounter order. Pure.
 */
object ClosingAggregateLines {
    /**
     * The aggregate's lines over [groups] (in the order given), the closing's VAT rows [vats], its Pfand by rate
     * [pfandByRate] and its drawer [takings].
     */
    fun of(
        groups: List<ClosingTaxGroups.Group>,
        vats: List<VatRecord>,
        pfandByRate: Map<String, ZBonPfandAggregator.PfandTotals>,
        takings: DrawerCashDerivation.Takings,
    ): List<KassenbuchDto.LineItemData> {
        val allLineItems = mutableListOf<KassenbuchDto.LineItemData>()
        val nonTaxableTips = takings.nonTaxableTips
        val saleNonCashByType = takings.saleNonCashByType
        val clearingCashByReceivableTender = takings.clearingCashByReceivableTender

        // The closing's tax groups, each with its `vat` row.
        val closingVats = vats.associateBy { it.id }
        groups.forEach { vat ->
            val rate =
                closingVats
                    .getValue(vat.vatId)
                    .vatRate
                    .toBigDecimal()
                    .toPercentage()
            val pfand =
                pfandByRate[rate]
                    ?: ZBonPfandAggregator.PfandTotals(BigDecimal.ZERO, BigDecimal.ZERO)
            // returned is ≤ 0, so subtracting it adds the deposit-return back out
            val standardAmount = vat.grossAmount - pfand.deposit - pfand.returned
            if (standardAmount.compareTo(BigDecimal.ZERO) != 0) {
                allLineItems.add(
                    KassenbuchDto.LineItemData(
                        vorzBetrag = standardAmount.toPlainString(),
                        ustSatz = rate,
                        belegtext = "TE$rate%",
                        kind = KassenbuchLineKind.STANDARD,
                    ),
                )
            }
            if (pfand.deposit.compareTo(BigDecimal.ZERO) != 0) {
                allLineItems.add(
                    KassenbuchDto.LineItemData(
                        vorzBetrag = pfand.deposit.toPlainString(),
                        ustSatz = rate,
                        belegtext = "TEPfand$rate%",
                        kind = KassenbuchLineKind.PFAND,
                    ),
                )
            }
            if (pfand.returned.compareTo(BigDecimal.ZERO) != 0) {
                allLineItems.add(
                    KassenbuchDto.LineItemData(
                        vorzBetrag = pfand.returned.toPlainString(),
                        ustSatz = rate,
                        belegtext = "TELeergut$rate%",
                        kind = KassenbuchLineKind.PFAND,
                    ),
                )
            }
        }

        // P1.3: an EMPLOYEE tip (TrinkgeldAN) is non-taxable and is NOT turnover, so P1.1
        // stopped storing it as a 0 % BillVatDetail row. It therefore no longer reaches
        // the closing's tax groups and no longer rides out of the loop above as a "TE0%" line —
        // but the cash IS in the drawer and netCashAmount now carries it, so it needs a
        // line of its own or the aggregate's lines stop summing to its own header.
        //
        // `ustSatz = "0"` is DELIBERATE and must stay (decided 2026-09-16, plan task
        // P1.3a; kept 2026-10 when the kind below was introduced). It no longer decides
        // anything about ACCOUNTS — see the next paragraph — it exists for the SIGNED
        // bytes, explained under SIGNING below.
        //
        // ACCOUNTS (2026-10, F51): the line is kind EMPLOYEE_TIP. Before, it was a
        // STANDARD line at rate "0" and DATEV booked it through income[STANDARD]["0"] —
        // 8100 (SKR03) / 4100 (SKR04), "steuerfreie Umsätze", a REVENUE account, for
        // money that is not turnover. EMPLOYEE_TIP resolves through its own special
        // slot instead (KassenbuchLineKind.specialBooking -> mapping.special
        // [EMPLOYEE_TIP], default 1590 / 1370 Durchlaufende Posten), which takes
        // precedence over the rate axis, so the "0" is never read for the account.
        // The slot is seeded for both charts and backfilled on read into mappings
        // stored before it existed (DatevAccountMappingDefaults.withBackfilledDefaults),
        // so the old failure mode the P1.3a note warned about — a rate-less tip line
        // falling to Resolution.Legacy and 409-ing the whole month — cannot occur on a
        // configured shop. The tip payout after the closing books the opposite leg on
        // the same slot. DatevBuchungsstapelEmployeeTipTest is the standing gate.
        //
        // The amount is cash AND card employee tips: a card tip is inside the card
        // payment the NON_CASH_PAYMENT line nets out below, so it reaches the drawer
        // as cash and is paid out from it. This aggregate is excluded from the DSFinV-K
        // export (`!isZbonAggregate`), so the CSV is unaffected; were it ever exported,
        // KassenbuchDsfinvkMapping maps the kind to TrinkgeldAN (key 5).
        //
        // SIGNING — none: this aggregate is no longer TSE-signed (spec 2026-10-09), so the
        // rate "0" below affects only the line model and DATEV, not any signed bytes.
        //
        // The Forderungsausgleich lines below are rate-less BY DESIGN and are therefore
        // absent from `umst`; they are pinned non-taxable by their own GV_TYP
        // (FORDERUNGSAUFLOESUNG) wherever a GV_TYP-aware path reads them, and they
        // resolve their DATEV account on the payment-type axis instead of the rate one.
        // Different mechanism — do not reason from one of these two lines to the other:
        // giving a clearing line `ustSatz = "0"` like the tip line above would re-book
        // revenue the invoice already booked AND change this aggregate's signed bytes.
        if (nonTaxableTips.compareTo(BigDecimal.ZERO) != 0) {
            allLineItems.add(
                KassenbuchDto.LineItemData(
                    vorzBetrag = nonTaxableTips.toPlainString(),
                    ustSatz = "0",
                    belegtext = "TE:Trinkgeld (AN)",
                    kind = KassenbuchLineKind.EMPLOYEE_TIP,
                ),
            )
        }

        saleNonCashByType.forEach { (paymentType, amount) ->
            allLineItems.add(
                KassenbuchDto.LineItemData(
                    vorzBetrag = amount.negate().toPlainString(),
                    belegtext = "TE:Unbare Zahlung: ${paymentType.name}",
                    kind = KassenbuchLineKind.NON_CASH_PAYMENT,
                    paymentTypeId = paymentType.id,
                ),
            )
        }

        // 4c-2c: the +clearingCash added to netCashAmount above needs its own line so the
        // aggregate's lines still sum to the header. A Forderungsausgleich is non-taxable
        // (key 5) — KassenbuchDsfinvkMapping routes RECEIVABLE_SETTLEMENT there.
        //
        // ONE LINE PER RECEIVABLE TENDER, each carrying that tender's paymentTypeId.
        // The line is rate-less, so KassenbuchAccountResolver resolves it on the
        // payment-type axis — through the SAME mapping.paymentTypes cell the invoice's
        // opening NON_CASH_PAYMENT leg booked through, which is why no new mapping cell,
        // seeded default or settings backfill is needed. Flattening the day's clearings
        // into one paymentTypeId-less line is what made EVERY cash clearing resolve to
        // Resolution.Legacy and 409 the whole period's Buchungsstapel (and the Belege
        // ZIP), on a shop whose mapping was fully configured.
        //
        // The aggregate is not signed (spec 2026-10-09), so the split cannot move any
        // signed payload; netCashAmount is a function of the SUMMED clearing cash, which
        // the split leaves unchanged.
        clearingCashByReceivableTender.forEach { (receivableTender, amount) ->
            if (amount.compareTo(BigDecimal.ZERO) == 0) return@forEach
            allLineItems.add(
                KassenbuchDto.LineItemData(
                    vorzBetrag = amount.toPlainString(),
                    belegtext =
                        receivableTender
                            ?.let { "TE:Forderungsausgleich (bar): ${it.name}" }
                            ?: "TE:Forderungsausgleich (bar)",
                    kind = KassenbuchLineKind.RECEIVABLE_SETTLEMENT,
                    paymentTypeId = receivableTender?.id,
                ),
            )
        }
        return allLineItems
    }

    /**
     * Refuses a closing that pays employee tips out ([payoutsRequested]) when its aggregate [lines] carry no
     * `EMPLOYEE_TIP` line: 409 `ZBON_TIP_PAYOUT_NOT_AVAILABLE`, naming Z-Bon [zbonNummer].
     */
    fun requirePayableTips(
        lines: List<KassenbuchDto.LineItemData>,
        payoutsRequested: Boolean,
        zbonNummer: Long,
    ) {
        if (!payoutsRequested || lines.any { it.kind == KassenbuchLineKind.EMPLOYEE_TIP }) return
        throw PosException(
            PosErrorCode.ZBON_TIP_PAYOUT_NOT_AVAILABLE,
            HttpStatusCode.Conflict,
            "Z-Bon $zbonNummer books no employee tip, so none can be paid out in it",
        )
    }
}
