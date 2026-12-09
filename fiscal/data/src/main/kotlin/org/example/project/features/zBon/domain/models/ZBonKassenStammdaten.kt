package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * The cash-register Stammdaten snapshot of a closing (DSFinV-K Tz. 3.2, audit round-7 C3): the `zbon.stamm_kasse_*`
 * columns `KassenStammdatenSnapshot.applyTo` writes, already resolved (every `ifBlank` default applied). [snapshotAt]
 * is the group's discriminator, the caller's clock at snapshot time. The terminals of the same snapshot are separate
 * `zbon_stamm_terminals` rows ([NewZBonStammTerminal]).
 */
data class ZBonKassenStammdaten(
    val snapshotAt: LocalDateTime,
    val brand: String,
    val modell: String,
    val swBrand: String,
    val swVersion: String,
)
