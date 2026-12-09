package org.example.project.features.kassenbuch.domain.models

import java.util.UUID

/**
 * What an Eigenbeleg (self-issued receipt) of a Kassenbuch entry says: the entry's [belegNr], [date] (German
 * `DD.MM.YYYY`), the German label of its [entryType], the formatted [amount] and the [description] (Belegtext), and the
 * employee it is stored for. With a non-blank [correctsBelegNr] it is a Storno-Eigenbeleg of that entry, naming
 * [correctsDate] and [reason].
 *
 * A data class on purpose: two contents are equal exactly when they render the same document, which is how a
 * writer that rendered before taking its lock checks, under the lock, that the rendered PDF still names the entry it
 * is about to book.
 */
data class EigenbelegContent(
    val belegNr: String,
    val date: String,
    val entryType: String,
    val amount: String,
    val description: String,
    val employeeId: UUID,
    val correctsBelegNr: String? = null,
    val correctsDate: String? = null,
    val reason: String? = null,
)
