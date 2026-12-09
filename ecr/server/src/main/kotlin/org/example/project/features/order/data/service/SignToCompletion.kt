package org.example.project.features.order.data.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.example.project.infrastructure.errors.PosException

/**
 * Runs [sign] — the TSE attempt of a committed Vorgang (an order or a cancellation batch) and every write that records
 * its outcome — wholly under [NonCancellable]. Nothing re-drives such a Vorgang later (`TsePendingSweeper` sweeps
 * forward bill sales only), so a caller cancelled while the TSE call is in flight must not stop the attempt, nor the
 * writes linking its signature or queueing it for Nachsignierung.
 *
 * [sign] returns the FAIL-mode rejection to throw (503 `TSE_SIGNING_FAILED`) after it reverted the Vorgang, or null.
 * When the caller was cancelled meanwhile, its cancellation is rethrown with that rejection attached as suppressed;
 * otherwise the rejection is thrown. Any other exception from [sign] propagates unchanged.
 */
internal suspend fun signToCompletion(sign: suspend () -> PosException?) {
    var rejection: PosException? = null
    try {
        withContext(NonCancellable) { rejection = sign() }
        currentCoroutineContext().ensureActive()
    } catch (e: CancellationException) {
        rejection?.let(e::addSuppressed)
        throw e
    }
    rejection?.let { throw it }
}
