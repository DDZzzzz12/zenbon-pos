package org.example.project.features.bill.domain.models

/** How a bill's signing ended when it did not throw. */
data class SignOrQueueResult(
    /** Signed online; the bill row now carries its TSE transaction. */
    val signed: Boolean,
    /** Handed to the Nachsignierung queue per the TSE failure policy. */
    val enqueued: Boolean,
)
