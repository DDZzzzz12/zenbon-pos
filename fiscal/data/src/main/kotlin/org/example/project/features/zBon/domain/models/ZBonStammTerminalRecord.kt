package org.example.project.features.zBon.domain.models

/**
 * One `zbon_stamm_terminals` row: a terminal as closing [zBonId]'s cash-register snapshot captured it. [terminalId] is
 * the TERMINAL_ID join key (`terminals.terminal_id`).
 */
data class ZBonStammTerminalRecord(
    val id: Long,
    val zBonId: Long,
    val terminalId: String,
    val terminalBrand: String?,
    val terminalModell: String?,
    val terminalSeriennr: String?,
    val terminalSwBrand: String,
    val terminalSwVersion: String?,
)
