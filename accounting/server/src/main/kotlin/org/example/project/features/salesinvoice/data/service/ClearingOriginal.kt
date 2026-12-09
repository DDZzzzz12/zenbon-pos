package org.example.project.features.salesinvoice.data.service

/**
 * What the till clearing bill takes over from the bill that opened the receivable: its table session (the clearing
 * bill is booked into it, as before) and its training flag.
 */
data class ClearingOriginal(
    val tableSessionId: Long,
    val isTraining: Boolean,
)
