package org.example.project.features.kassenbuch.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.example.project.core.error.PosErrorCode
import org.example.project.core.locks.FiscalLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.RetryConfig
import org.slf4j.LoggerFactory

/**
 * Books a Kassenbuch write whose Eigenbelege are all-or-nothing with its entries, while rendering those PDFs outside
 * any transaction (fiscal slice 4, lead ruling 1).
 *
 * One attempt:
 * 1. a read-only pre-check, `tx.run { plan() }`: the guards in their order, the numbers peeked, the Eigenbeleg contents;
 *    a refusal there renders nothing;
 * 2. every content rendered, outside any transaction (files written, no rows);
 * 3. the locked write, `tx.run(write = true)`, whose first statement takes `FiscalLocks.CASH_LEDGER`: [book] runs
 *    `plan` again under the lock (the binding guards and numbers) and compares its contents, and its binding values,
 *    with the pre-check's. Equal, it records the rendered documents' rows and runs `write` with the re-derived plan
 *    and those document ids, in that one transaction. Different, it writes nothing and the attempt is superseded.
 *
 * A superseded attempt starts again from the pre-check; its PDF files stay in the storage with no row pointing at
 * them. After [maxAttempts] attempts (`RetryConfig.AGGRESSIVE.maxAttempts`) the call is refused with
 * `VALIDATION_FAILED` / 409, naming the book whose Eigenbeleg changed (or, when no attempt named an Eigenbeleg, saying the
 * book was closed or changed by someone else in the meantime). This loop is not a retry on database errors:
 * an SQL failure of either transaction ends the call as it is.
 *
 * Cancellation: each attempt checks it before its pre-check and before its locked write, so a request cancelled
 * before the commit writes nothing. The locked write itself runs under [NonCancellable]: the commit happens inside
 * `tx.run`, and a cancellation observed on its way back must not lose the result of a committed write (ruling 4). The
 * caller continues from the returned result under `NonCancellable` too.
 */
class PrerenderedEigenbelege(
    private val documents: KassenbuchDocuments,
    private val tx: Transactor,
    private val engine: DatabaseEngine,
    private val maxAttempts: Int = RetryConfig.AGGRESSIVE.maxAttempts,
) {
    private val logger = LoggerFactory.getLogger(PrerenderedEigenbelege::class.java)

    /**
     * Books [write] with the Eigenbelege [contentsOf] its plan names; see the class KDoc.
     *
     * @param plan the guards and the numbers; runs in the pre-check and again under the lock. Non-suspend, caller's
     *   transaction; it must not write.
     * @param contentsOf the Eigenbelege the plan books, in the order their ids reach [write].
     * @param bookNamesOf the name of the cash book each content belongs to, aligned with [contentsOf]: the 409 names
     *   the book of the first content whose own Beleg-Nr moved, else of the first content that changed, else the first.
     * @param bindingOf what else of the plan must not change between the pre-check and the lock, beyond the contents
     *   (the cash-book close: its period and book balance, which a close without a difference renders nothing of).
     *   Nothing by default.
     * @param write the writes, given the plan re-derived under the lock and the recorded document ids.
     */
    suspend fun <P, R> book(
        plan: () -> P,
        contentsOf: (P) -> List<EigenbelegContent>,
        bookNamesOf: (P) -> List<String>,
        bindingOf: (P) -> Any? = { null },
        write: (P, List<Long>) -> R,
    ): R {
        var lastSuperseded = Outcome.Superseded(bookName = "", withoutEigenbeleg = false)
        repeat(maxAttempts) { attempt ->
            currentCoroutineContext().ensureActive()
            val precheck = tx.run { plan() }
            val contents = contentsOf(precheck)
            val binding = bindingOf(precheck)
            val rendered = contents.map { documents.renderEigenbeleg(it) }
            currentCoroutineContext().ensureActive()
            when (val outcome = lockedWrite(Attempt(plan, contentsOf, bookNamesOf, bindingOf, write), contents, binding, rendered)) {
                is Outcome.Written -> return outcome.value
                is Outcome.Superseded -> {
                    lastSuperseded = outcome
                    logger.info(
                        "PrerenderedEigenbelege.book: attempt {} of {} superseded, cash book '{}' changed during the render",
                        attempt + 1,
                        maxAttempts,
                        outcome.bookName,
                    )
                }
            }
        }
        throw supersededRefusal(lastSuperseded)
    }

    /**
     * The 409 after [maxAttempts] superseded attempts, worded by the last one: when neither its pre-check nor its
     * locked re-derivation named an Eigenbeleg (a cash-book close whose count matched the book both times), nothing was
     * rendered, and the refusal says that the book was closed or changed by someone else (follow-up 16).
     */
    private fun supersededRefusal(last: Outcome.Superseded): PosException {
        val detail =
            if (last.withoutEigenbeleg) {
                "Cash book '${last.bookName}' was closed or changed by someone else in the meantime; please reload the screen and try again"
            } else {
                "Cash book '${last.bookName}' changed while its Eigenbeleg was rendered; please try again"
            }
        return PosException(PosErrorCode.VALIDATION_FAILED, HttpStatusCode.Conflict, detail)
    }

    /**
     * Step 3 of one attempt, under [NonCancellable] from the lock to the commit. A [CancellationException] observed
     * after `tx.run` returned is ignored: the write is committed, so its result is handed on.
     */
    private suspend fun <P, R> lockedWrite(
        attempt: Attempt<P, R>,
        contents: List<EigenbelegContent>,
        binding: Any?,
        rendered: List<RenderedEigenbeleg>,
    ): Outcome<R> {
        var committed: Outcome<R>? = null
        return try {
            withContext(NonCancellable) {
                try {
                    tx.run(write = true) {
                        // FIRST statement: serialises every Kassenbuch writer and the Z-Bon closing (R7-D9), and
                        // makes the re-derived plan below the binding one.
                        engine.writeLock.lock(FiscalLocks.CASH_LEDGER)
                        val current = attempt.plan()
                        val now = attempt.contentsOf(current)
                        if (now != contents || attempt.bindingOf(current) != binding) {
                            throw SupersededAttempt(
                                Outcome.Superseded(
                                    bookName = changedBookName(now, contents, attempt.bookNamesOf(current)),
                                    withoutEigenbeleg = contents.isEmpty() && now.isEmpty(),
                                ),
                            )
                        }
                        val documentIds = rendered.map(documents::recordEigenbeleg)
                        Outcome.Written(attempt.write(current, documentIds))
                    }
                } catch (e: SupersededAttempt) {
                    e.outcome
                }.also { committed = it }
            }
        } catch (e: CancellationException) {
            committed ?: throw e
        }
    }

    /**
     * The book whose Eigenbeleg changed between [rendered] and [now]: first the content whose own Beleg-Nr moved, then
     * the first content that differs at all, else the first book. Own number first, because one content can name
     * another book's number (a transfer's out leg names the in leg's), and then differs although only the other book
     * changed.
     */
    private fun changedBookName(
        now: List<EigenbelegContent>,
        rendered: List<EigenbelegContent>,
        names: List<String>,
    ): String {
        val indices = 0 until maxOf(now.size, rendered.size)
        val index =
            indices.firstOrNull { now.getOrNull(it)?.belegNr != rendered.getOrNull(it)?.belegNr }
                ?: indices.firstOrNull { now.getOrNull(it) != rendered.getOrNull(it) }
                ?: 0
        return names.getOrElse(index) { names.firstOrNull().orEmpty() }
    }

    /** The caller's functions of one [book] call. */
    private class Attempt<P, R>(
        val plan: () -> P,
        val contentsOf: (P) -> List<EigenbelegContent>,
        val bookNamesOf: (P) -> List<String>,
        val bindingOf: (P) -> Any?,
        val write: (P, List<Long>) -> R,
    )

    /** What one attempt's locked write ended with. */
    private sealed interface Outcome<out R> {
        data class Written<R>(
            val value: R,
        ) : Outcome<R>

        /** [withoutEigenbeleg]: neither the rendered nor the re-derived plan named an Eigenbeleg; only its binding moved. */
        data class Superseded(
            val bookName: String,
            val withoutEigenbeleg: Boolean,
        ) : Outcome<Nothing>
    }

    /** Thrown inside the locked transaction to roll it back when the re-derived contents differ from the rendered. */
    private class SupersededAttempt(
        val outcome: Outcome.Superseded,
    ) : Exception("Eigenbeleg superseded: cash book '${outcome.bookName}' changed during the render")
}
