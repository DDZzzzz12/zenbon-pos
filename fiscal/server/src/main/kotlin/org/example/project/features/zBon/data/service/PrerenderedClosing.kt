package org.example.project.features.zBon.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import org.example.project.core.error.PosErrorCode
import org.example.project.core.locks.FiscalLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.Isolation
import org.example.project.features.kassenbuch.data.service.BoundEigenbelege
import org.example.project.features.kassenbuch.data.service.InClosingEigenbelege
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.RetryConfig
import org.example.project.utils.errorHandling.withRetryThrows
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory

/**
 * Runs a Z-Bon closing's phase 1 with its in-closing Eigenbelege rendered before its locked transaction and bound in
 * it (lead ruling 6, (A″)). The closing's twin of the Kassenbuch writers' `PrerenderedEigenbelege`, which is the
 * precedent; a sibling rather than a reuse, because the closing's transaction runs under the session-level
 * `CASH_LEDGER` lock at REPEATABLE READ with a database retry inside, and binds per writer rather than all at once.
 *
 * Nothing is written before the bind, so a closing burns no identity or sequence value it would not burn anyway: a
 * rolled-back insert keeps its id on PostgreSQL, and `kassenbuch_header.id` is the DSFinV-K `BON_ID`
 * (`KB-<id>`). One attempt:
 * 1. when the closing needs a signer, a read-only pre-check in its own REPEATABLE READ transaction, holding no lock:
 *    [ClosingEigenbelegForecaster.forecast] at a booking instant it reads itself. A closing without a signer books no
 *    Eigenbeleg in itself and pre-checks nothing;
 * 2. every forecast Eigenbeleg rendered, with no transaction open and no lock held (files written, no rows); a render
 *    failure ends the call with nothing written;
 * 3. the bind: the session-level `CASH_LEDGER` lock, the database retry (CONSERVATIVE), one REPEATABLE READ write
 *    transaction whose first statement is the re-entrant transaction-level lock. [bind] runs the closing's phase 1 in
 *    it: its first statements (closer, shop, table release, signer, open business) insert nothing; then it calls
 *    [Binding.bookingInstant], which reads the closing's ONE booking instant and re-derives the forecast at it in the
 *    transaction's snapshot. A forecast that differs from the rendered one throws [ClosingSuperseded] before the first
 *    insert, so the rollback burns nothing; equal, the writers take the rendered Eigenbelege from [Binding.eigenbelege]
 *    in booking order, and the transaction commits only once every one was taken.
 *
 * A superseded attempt releases the lock and starts again from the pre-check; its files stay in the storage with no
 * row. After [maxAttempts] attempts (`RetryConfig.AGGRESSIVE.maxAttempts`) the closing is refused with
 * `VALIDATION_FAILED` / 409. The pre-check and the render never hold the lock, and the loop never runs inside it: under
 * the session lock the closing owns one pinned connection.
 *
 * A midnight or month boundary between the pre-check and the bind changes the forecast's date or numbers, so it is a
 * supersession too, caught before any insert. Inside the bind nothing the forecast read can move (one snapshot under
 * `CASH_LEDGER`), so a writer asking for an Eigenbeleg other than the next rendered one is a defect: [BoundEigenbelege]
 * throws an `IllegalStateException` (500) and the transaction rolls back.
 *
 * Cancellation: checked before each pre-check, before each bind and once the lock is granted. From there the bind runs
 * under [NonCancellable], its database retry included: a started save runs to its commit or its rollback, and a
 * cancellation observed on the way out of a committed bind does not lose its result. A superseded bind returns
 * normally, and the next attempt's check stops a cancelled request.
 */
class PrerenderedClosing(
    private val forecaster: ClosingEigenbelegForecaster,
    private val documents: KassenbuchDocuments,
    private val engine: DatabaseEngine,
    private val shops: ShopInfoRepository,
    private val cashBooks: CashBookRecordRepository,
    private val maxAttempts: Int = RetryConfig.AGGRESSIVE.maxAttempts,
) {
    private val logger = LoggerFactory.getLogger(PrerenderedClosing::class.java)
    private val tx = engine.transactor

    /** What [close]'s bind is handed: the booking instant that binds the forecast, and the rendered Eigenbelege. */
    internal inner class Binding(
        private val request: ClosingRequest,
        private val needsSigner: Boolean,
        private val expected: ClosingEigenbelegForecast,
        rendered: List<RenderedEigenbeleg>,
    ) {
        private val bound = BoundEigenbelege(rendered, documents)
        private var at: LocalDateTime? = null

        /** Where the closing's writers take their Eigenbelege. */
        val eigenbelege: InClosingEigenbelege get() = bound

        /**
         * Reads the closing's one booking instant and, for a closing that needs a signer, re-derives the forecast at it in
         * the bind's snapshot. Call it once, before the closing's first insert. Throws [ClosingSuperseded] when the
         * forecast differs from the one rendered.
         */
        fun bookingInstant(): BoundInstant {
            check(at == null) { "the closing's booking instant was already read" }
            val now = currentTimeStamp()
            if (needsSigner && forecaster.forecast(request, now) != expected) throw ClosingSuperseded()
            at = now
            return BoundInstant(now)
        }

        /** Every rendered Eigenbeleg was taken, and the forecast was bound. */
        fun requireBound() {
            checkNotNull(at) { "the closing wrote without binding its forecast" }
            bound.requireAllUsed()
        }
    }

    /**
     * Runs [bind] (the closing's phase 1, non-suspend, in the locked transaction) with its Eigenbelege forecast for
     * [request], rendered and bound; see the class KDoc. When [needsSigner] and the shop has no fiscal book yet, the
     * Ladenkasse is created first in a transaction of its own (lead ruling Q7), as `getClosingReadiness` does.
     */
    internal suspend fun <R> close(
        request: ClosingRequest,
        needsSigner: Boolean,
        bind: (Binding) -> R,
    ): R {
        if (needsSigner) createFiscalBookIfMissing()
        repeat(maxAttempts) { attempt ->
            currentCoroutineContext().ensureActive()
            val expected =
                if (needsSigner) {
                    tx.run(isolation = Isolation.REPEATABLE_READ) { forecaster.forecast(request, currentTimeStamp()) }
                } else {
                    ClosingEigenbelegForecast.Contents(emptyList())
                }
            val rendered = (expected as? ClosingEigenbelegForecast.Contents)?.contents.orEmpty().map { documents.renderEigenbeleg(it) }
            currentCoroutineContext().ensureActive()
            when (val outcome = lockedBind(request, needsSigner, expected, rendered, bind)) {
                is Outcome.Written -> return outcome.value
                Outcome.Superseded ->
                    logger.info(
                        "PrerenderedClosing.close: attempt {} of {} superseded, the Ladenkasse changed while the closing's Eigenbelege were rendered",
                        attempt + 1,
                        maxAttempts,
                    )
            }
        }
        throw PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.Conflict,
            "The Ladenkasse changed while the closing's Eigenbelege were rendered; please try again",
        )
    }

    /**
     * The shop's Ladenkasse, created in its own write transaction when the shop has none yet. That transaction takes
     * `CASH_LEDGER` first, so two closings (or a closing and a Kassenbuch write) creating it at once serialise and the
     * second finds the first's book. `getClosingReadiness` creates it without the lock; when its insert wins the race,
     * ours fails on the one-fiscal-book-per-shop check or index and is rolled back, and the book it left is re-read
     * after that rollback: only when there is still none does the failure stand.
     */
    private suspend fun createFiscalBookIfMissing() {
        val shopId = tx.run { shops.first()?.shopId?.takeIf { cashBooks.fiscalOf(it) == null } } ?: return
        try {
            tx.run(write = true) {
                engine.writeLock.lock(FiscalLocks.CASH_LEDGER)
                cashBooks.fiscalBookFor(shopId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The insert's failure is what the caller must see; a failing re-read only rides along with it.
            val concurrent =
                try {
                    tx.run { cashBooks.fiscalOf(shopId) }
                } catch (reread: CancellationException) {
                    throw reread
                } catch (reread: Exception) {
                    e.addSuppressed(reread)
                    throw e
                }
            if (concurrent == null) throw e
            logger.info("PrerenderedClosing.close: shop {}'s Ladenkasse was created concurrently; using it", shopId)
        }
    }

    /**
     * Step 3 of one attempt. Cancellable until the lock is granted; from there under [NonCancellable]. A
     * [CancellationException] observed after a committed bind returned is ignored: its result is handed on.
     */
    private suspend fun <R> lockedBind(
        request: ClosingRequest,
        needsSigner: Boolean,
        expected: ClosingEigenbelegForecast,
        rendered: List<RenderedEigenbeleg>,
        bind: (Binding) -> R,
    ): Outcome<R> {
        var committed: Outcome<R>? = null
        return try {
            engine.writeLock.withSessionLock(FiscalLocks.CASH_LEDGER) {
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    try {
                        withRetryThrows(operationName = "createReport", config = RetryConfig.CONSERVATIVE) {
                            tx.run(write = true, isolation = Isolation.REPEATABLE_READ) {
                                // Re-entrant: this connection already holds CASH_LEDGER at session level, so this is
                                // granted at once and only states the lock this transaction runs under. The snapshot
                                // this first statement fixes is therefore taken after the lock was granted.
                                engine.writeLock.lock(FiscalLocks.CASH_LEDGER)
                                val binding = Binding(request, needsSigner, expected, rendered)
                                val value = bind(binding)
                                binding.requireBound()
                                Outcome.Written(value)
                            }
                        }
                    } catch (e: ClosingSuperseded) {
                        Outcome.Superseded
                    }.also { committed = it }
                }
            }
        } catch (e: CancellationException) {
            committed ?: throw e
        }
    }

    /** What one attempt's bind ended with. */
    private sealed interface Outcome<out R> {
        data class Written<R>(
            val value: R,
        ) : Outcome<R>

        data object Superseded : Outcome<Nothing>
    }
}
