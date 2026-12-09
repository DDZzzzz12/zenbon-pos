package org.example.project.features.kassenbuch.data.service

/** What one DATEV Kassenbuch export reads in its one transaction: the default shop's name and the period's [entries]. */
data class KassenbuchExportSnapshot(
    val shopName: String,
    val entries: List<KassenbuchExportEntry>,
)
