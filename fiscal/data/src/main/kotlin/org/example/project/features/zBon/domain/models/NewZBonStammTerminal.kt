package org.example.project.features.zBon.domain.models

/** A `zbon_stamm_terminals` row to insert for a closing: one live terminal in export form. */
data class NewZBonStammTerminal(
    val terminalId: String,
    val terminalBrand: String?,
    val terminalModell: String?,
    val terminalSeriennr: String?,
    val terminalSwBrand: String,
    val terminalSwVersion: String?,
)
