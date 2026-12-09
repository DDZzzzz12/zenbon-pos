/**
 * Implementation of CardPaymentService for card payment authorization.
 *
 * Handles authorizing card payments through a ZVT-compatible terminal,
 * managing terminal busy state, storing transaction records, and
 * providing real-time intermediate status streaming.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from Result<T, Error> in Stage B Batch 9.
 *
 * @since 1.0.0
 */
package org.example.project.features.cardTerminal.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.example.project.core.domain.dto.cardTerminal.CardTransactionDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.cardTerminal.domain.models.CardTransactionRecord
import org.example.project.features.cardTerminal.domain.models.NewCardTransaction
import org.example.project.features.cardTerminal.domain.repository.CardTerminalRepository
import org.example.project.features.cardTerminal.domain.repository.CardTransactionRepository
import org.example.project.features.cardTerminal.domain.service.CardPaymentService
import org.example.project.features.cardTerminal.zvt.client.ZvtClient
import org.example.project.features.cardTerminal.zvt.models.ZvtTransactionResult
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory
import java.util.UUID
import org.example.project.features.bill.domain.requireMayBillAs as requireRoleMayBill

/**
 * Implementation of [CardPaymentService].
 *
 * Delegates ZVT network calls to the ZvtClient obtained from [CardTerminalServiceImpl].
 * Stores approved transactions in the database via [CardTransactionRepository].
 *
 * No ZVT I/O runs inside a transaction: an authorization claims the terminal (one transaction, committed), talks
 * to the device with none open, records the result in a second and releases the terminal in a third.
 *
 * @property terminalService Provides access to active ZvtClient and ZvtMessageHandler instances
 * @property terminals Claims and releases the terminal's busy flag
 * @property transactions Persists card transaction records
 * @property employees Resolves the employee a card payment is attributed to ([requireMayBillAs], the station-account guard)
 * @property tx The transaction boundary
 */
class CardPaymentServiceImpl(
    private val terminalService: CardTerminalServiceImpl,
    private val terminals: CardTerminalRepository,
    private val transactions: CardTransactionRepository,
    private val employees: EmployeeRepository,
    private val tx: Transactor,
) : CardPaymentService {
    private val logger = LoggerFactory.getLogger(CardPaymentServiceImpl::class.java)

    override suspend fun authorizePayment(
        terminalId: Long,
        amountCents: Long,
        currency: String,
    ): CardTransactionDto.CardTransactionResponseDto {
        val client = terminalService.getClient(terminalId) ?: throw cardTerminalDisconnected(terminalId)

        claimTerminal(terminalId)
        try {
            // The claim committed even if the caller went away meanwhile; leave through the release below.
            currentCoroutineContext().ensureActive()
            val r = authorizeOnDevice(client, terminalId, amountCents, currency)
            if (!r.approved) {
                logger.info("Payment declined for terminal $terminalId: ${r.errorDescription}")
                throw cardTransactionDeclined(r.errorDescription ?: "declined")
            }
            return recordApproved(r.toNewTransaction(terminalId, currency))
        } finally {
            releaseTerminal(terminalId)
        }
    }

    override suspend fun requireMayBillAs(employeeId: String) {
        val role =
            tx.run {
                runCatching { UUID.fromString(employeeId) }
                    .getOrNull()
                    ?.let { employees.getEmployeeById(it) }
                    ?.role
            } ?: throw PosException(
                PosErrorCode.AUTH_FORBIDDEN,
                HttpStatusCode.Forbidden,
                "No billing under an unknown employee",
            )
        requireRoleMayBill(role)
    }

    override suspend fun linkTransactionToPayment(
        cardTransactionId: Long,
        paymentId: Long,
    ) {
        tx.run(write = true) {
            if (!transactions.exists(cardTransactionId) || !transactions.paymentExists(paymentId)) {
                throw cardTransactionNotFound(cardTransactionId)
            }
            transactions.setPayment(cardTransactionId, paymentId)
        }
    }

    override fun getIntermediateStatusFlow(terminalId: Long): Flow<Pair<Int, String>> {
        val handler = terminalService.getMessageHandler(terminalId) ?: return emptyFlow()
        return handler.intermediateStatusFlow.map { status -> Pair(status.code, status.description) }
    }

    override suspend fun abortPayment(terminalId: Long) {
        val client = terminalService.getClient(terminalId) ?: throw cardTerminalDisconnected(terminalId)
        try {
            client.abort()
        } catch (e: PosException) {
            throw cardTransactionAborted(e.message ?: "abort failed")
        } catch (e: Exception) {
            logger.error("Failed to abort payment on terminal $terminalId: ${e.message}", e)
            throw cardTerminalUnreachable(terminalId, e.message ?: "I/O", cause = e)
        }
    }

    // ===== Helpers =====

    /**
     * Marks the terminal busy in one conditional UPDATE (Decision 11): of two concurrent authorizations exactly one
     * claims it, the other gets 409. Committed before the device is touched.
     *
     * Runs [NonCancellable]: a cancellation landing after the commit but before `tx.run` returns would otherwise throw
     * out of here with the flag set and no `finally` to clear it. The caller checks for cancellation once inside its
     * `try`.
     */
    private suspend fun claimTerminal(terminalId: Long) {
        withContext(NonCancellable) {
            tx.run(write = true) {
                if (terminals.claimBusy(terminalId)) return@run
                if (terminals.getById(terminalId) == null) throw NoSuchElementException("CardTerminal not found: $terminalId")
                throw cardTerminalBusy(terminalId)
            }
        }
    }

    /**
     * Clears the busy flag after a claimed authorization, whatever its outcome, including cancellation (the SSE client
     * went away mid-authorization): [NonCancellable], since every `Transactor.run` starts with a `withContext` that a
     * cancelled coroutine would refuse before the UPDATE. A database failure here is only logged.
     */
    private suspend fun releaseTerminal(terminalId: Long) {
        withContext(NonCancellable) {
            try {
                val released = tx.run(write = true) { terminals.releaseBusy(terminalId) }
                if (!released) logger.warn("Failed to clear busy state for terminal $terminalId: terminal not found")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Failed to clear busy state for terminal $terminalId: ${e.message}")
            }
        }
    }

    /**
     * Records an approval the terminal has already given, [NonCancellable]: once the card is charged, a caller that goes
     * away (the SSE client) must not leave it without its `card_transaction` row.
     */
    private suspend fun recordApproved(approved: NewCardTransaction): CardTransactionDto.CardTransactionResponseDto =
        withContext(NonCancellable) {
            tx.run(write = true) { transactions.create(approved).toResponse() }
        }

    /**
     * Runs the ZVT authorization (no transaction open), mapping every device failure to 503 unreachable. A
     * cancellation is not a device failure and is rethrown as is.
     */
    private suspend fun authorizeOnDevice(
        client: ZvtClient,
        terminalId: Long,
        amountCents: Long,
        currency: String,
    ): ZvtTransactionResult =
        try {
            client.authorize(amountCents, currencyCode(currency))
        } catch (e: PosException) {
            throw cardTerminalUnreachable(terminalId, e.message ?: "protocol error", cause = e)
        } catch (e: java.io.IOException) {
            throw cardTerminalUnreachable(terminalId, e.message ?: "I/O", cause = e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Authorize failed for terminal $terminalId: ${e.message}", e)
            throw cardTerminalUnreachable(terminalId, e.message ?: "unknown", cause = e)
        }

    private fun ZvtTransactionResult.toNewTransaction(
        terminalId: Long,
        currency: String,
    ) = NewCardTransaction(
        cardTerminalId = terminalId,
        traceNumber = traceNumber?.toString() ?: "0",
        receiptNumber = receiptNumber?.toString(),
        amountCents = amountCents,
        currency = currency.uppercase(),
        cardType = cardType,
        cardTypeName = cardTypeName,
        panLast4 = pan?.takeLast(4),
        expiryDate = expiryDate,
        aid = aid,
        paymentType = paymentTypeName ?: "CARD",
        resultCode = resultCode,
        receiptTextMerchant = receiptText.joinToString("\n").takeIf { it.isNotBlank() },
        receiptTextCustomer = null,
        transactionTime = currentTimeStamp(),
    )

    private fun currencyCode(currency: String): Int =
        when (currency.uppercase()) {
            "EUR" -> 978
            "USD" -> 840
            "GBP" -> 826
            "CHF" -> 756
            else -> 978
        }

    // ===== Mapping =====

    private fun CardTransactionRecord.toResponse(): CardTransactionDto.CardTransactionResponseDto =
        CardTransactionDto.CardTransactionResponseDto(
            id = id,
            paymentId = paymentId,
            cardTerminalId = cardTerminalId,
            traceNumber = traceNumber,
            receiptNumber = receiptNumber,
            amountCents = amountCents,
            currency = currency,
            cardType = cardType,
            cardTypeName = cardTypeName,
            panLast4 = panLast4,
            expiryDate = expiryDate,
            aid = aid,
            paymentType = paymentType,
            resultCode = resultCode,
            receiptTextMerchant = receiptTextMerchant,
            receiptTextCustomer = receiptTextCustomer,
            transactionTime = transactionTime.toString(),
            createdAt = createdAt.toString(),
        )

    // ===== PosException helpers =====

    private fun cardTerminalDisconnected(id: Long) =
        PosException(
            PosErrorCode.CARD_TERMINAL_DISCONNECTED,
            HttpStatusCode.ServiceUnavailable,
            "Card terminal $id disconnected",
        )

    private fun cardTerminalBusy(id: Long) =
        PosException(
            PosErrorCode.CARD_TERMINAL_BUSY,
            HttpStatusCode.Conflict,
            "Card terminal $id is busy",
        )

    private fun cardTerminalUnreachable(
        id: Long,
        msg: String,
        cause: Throwable? = null,
    ) = PosException(
        PosErrorCode.CARD_TERMINAL_UNREACHABLE,
        HttpStatusCode.ServiceUnavailable,
        "Card terminal $id unreachable: $msg",
        cause = cause,
    )

    private fun cardTransactionDeclined(reason: String) =
        PosException(
            PosErrorCode.CARD_TRANSACTION_DECLINED,
            HttpStatusCode.PaymentRequired,
            "Card transaction declined: $reason",
        )

    private fun cardTransactionAborted(reason: String) =
        PosException(
            PosErrorCode.CARD_TRANSACTION_ABORTED,
            HttpStatusCode.Conflict,
            "Card transaction aborted: $reason",
        )

    private fun cardTransactionNotFound(id: Long) =
        PosException(
            PosErrorCode.CARD_TRANSACTION_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Card transaction $id not found",
        )
}
