package org.example.project.features.kassenbuch.domain.models

/** The cash book a Kassenbuch entry belongs to, as far as its TSE signing needs to know it. */
data class KassenbuchSigningBook(
    val isFiscal: Boolean,
    val name: String,
)
