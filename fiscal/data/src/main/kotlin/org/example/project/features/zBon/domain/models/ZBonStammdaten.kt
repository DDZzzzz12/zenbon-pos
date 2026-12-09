package org.example.project.features.zBon.domain.models

/**
 * The shop Stammdaten snapshot of a closing (DSFinV-K Tz. 3.2, audit KABS-2): the `zbon.stamm_*` columns
 * `StammdatenSnapshot.applyTo` writes, in the form it writes them ([plz] already left-padded to 5 digits, [land] raw).
 * [name] is the "snapshot present" discriminator, so it is never null here. [stnr] and [ustId] are alternatives and
 * each may be null.
 */
data class ZBonStammdaten(
    val name: String,
    val strasse: String,
    val plz: String,
    val ort: String,
    val land: String,
    val stnr: String?,
    val ustId: String?,
)
