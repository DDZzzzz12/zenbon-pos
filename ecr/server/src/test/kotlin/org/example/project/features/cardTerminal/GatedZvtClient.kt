package org.example.project.features.cardTerminal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import org.example.project.features.cardTerminal.zvt.client.ZvtClient
import org.example.project.features.cardTerminal.zvt.models.ZvtConfig
import org.example.project.features.cardTerminal.zvt.models.ZvtDisplayInputResult
import org.example.project.features.cardTerminal.zvt.models.ZvtReadCardResult
import org.example.project.features.cardTerminal.zvt.models.ZvtTerminalStatus
import org.example.project.features.cardTerminal.zvt.models.ZvtTransactionResult
import java.util.concurrent.atomic.AtomicInteger

/**
 * A card terminal double whose [authorize] counts the call, signals [entered] and then suspends until the test
 * completes [outcome] (a result, or an exception for a device failure). Every other operation is unused and fails.
 *
 * With [cancelCallerOnReturn] the double cancels the calling coroutine's job just before it hands back the outcome:
 * the terminal has answered (the card is charged) and the caller is cancelled before it can record the result, as when
 * the SSE client goes away at that moment. The same applies to [endOfDay], which answers [endOfDayResult] at once.
 */
class GatedZvtClient(
    private val cancelCallerOnReturn: Boolean = false,
    private val endOfDayResult: ZvtTransactionResult? = null,
) : ZvtClient {
    val authorizeCalls = AtomicInteger()
    val entered = CompletableDeferred<Unit>()
    val outcome = CompletableDeferred<ZvtTransactionResult>()

    override suspend fun authorize(
        amountCents: Long,
        currencyCode: Int,
    ): ZvtTransactionResult {
        authorizeCalls.incrementAndGet()
        entered.complete(Unit)
        val result = outcome.await()
        if (cancelCallerOnReturn) currentCoroutineContext().job.cancel()
        return result
    }

    override suspend fun register(config: ZvtConfig): ZvtTerminalStatus = unused()

    override suspend fun reversal(receiptNumber: Int): ZvtTransactionResult = unused()

    override suspend fun refund(amountCents: Long): ZvtTransactionResult = unused()

    override suspend fun preAuthorize(amountCents: Long): ZvtTransactionResult = unused()

    override suspend fun bookPreAuthorization(
        receiptNumber: Int,
        amountCents: Long,
    ): ZvtTransactionResult = unused()

    override suspend fun endOfDay(): ZvtTransactionResult {
        val result = endOfDayResult ?: unused()
        if (cancelCallerOnReturn) currentCoroutineContext().job.cancel()
        return result
    }

    override suspend fun printTotals(): ZvtTransactionResult = unused()

    override suspend fun abort() = unused()

    override suspend fun statusEnquiry(): ZvtTerminalStatus = unused()

    override suspend fun diagnosis(): ZvtTransactionResult = unused()

    override suspend fun logOff() = unused()

    override suspend fun resetTerminal(): ZvtTransactionResult = unused()

    override suspend fun initialization(): ZvtTransactionResult = unused()

    override suspend fun readCard(timeoutSeconds: Int): ZvtReadCardResult = unused()

    override suspend fun displayText(
        lines: List<String>,
        durationSeconds: Int,
        beeps: Int,
    ) = unused()

    override suspend fun displayTextWithInput(
        lines: List<String>,
        timeoutSeconds: Int,
        beeps: Int,
        minLength: Int,
        maxLength: Int,
    ): ZvtDisplayInputResult = unused()

    override suspend fun sendTurnoverTotals(turnoverData: ByteArray): ZvtTransactionResult = unused()

    override fun getStatus(): ZvtTerminalStatus = unused()

    private fun unused(): Nothing = error("not used by the card payment tests")
}
