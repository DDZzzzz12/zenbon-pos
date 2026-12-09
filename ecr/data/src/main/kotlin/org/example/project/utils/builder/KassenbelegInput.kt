package org.example.project.utils.builder

import org.example.project.core.domain.enums.tse.BonType
import java.math.BigDecimal

/**
 * Everything a Kassenbeleg-V1 `processData` is built from ([ProcessDataBuilder.buildKassenbeleg]), as plain values:
 * the [bonType], the VAT rows, the payments and the [nonTaxableExtra] that belongs in the 5th ("nicht steuerbar")
 * brutto slot without being a VAT row (today only a TrinkgeldAN employee tip, see `NonTaxableTipCarrier`).
 *
 * The bill records fill it (`KassenbelegInput.forSale`/`forStorno` in ecr-data `KassenbelegInputs`, which the live
 * sale and Storno, the fiscal sweeper and the accounting clearing bill call), reading the stored rows, so every amount
 * is at the column scale; `ProcessDataBuilder.buildBelegabbruch` builds an empty one.
 */
data class KassenbelegInput(
    val bonType: BonType,
    val vatRows: List<KassenbelegVatRow>,
    val payments: List<KassenbelegPayment>,
    val nonTaxableExtra: BigDecimal,
) {
    companion object
}
