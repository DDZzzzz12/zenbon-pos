package org.example.project.features.document.data.service

/** The two invoice ids of a Storno pair: the cancelled original and the correction that cancels it. */
data class InvoiceStornoPairIds(
    val originalId: Long,
    val correctionId: Long,
)
