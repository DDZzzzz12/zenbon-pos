package org.example.project.features.zBon.data.service

import org.example.project.features.kassenbuch.domain.models.EigenbelegContent

/**
 * What a closing will book as Eigenbelege inside itself, derived from reads before anything is written (lead ruling 6,
 * (A″)). The closing renders a [Contents] forecast before its locked transaction and re-derives the forecast there,
 * before its first insert: two forecasts are the same exactly when they are equal.
 */
sealed interface ClosingEigenbelegForecast {
    /**
     * The in-closing Eigenbelege in booking order: the top-up's OUT and IN legs, the cash payouts in plan order, the
     * count's difference, the Geldtransit's OUT and IN legs. Empty when the closing books none.
     */
    data class Contents(
        val contents: List<EigenbelegContent>,
    ) : ClosingEigenbelegForecast

    /** The closing is refused on this snapshot, for certain: nothing is rendered, and the bind raises base's refusal. */
    data object Refused : ClosingEigenbelegForecast
}
