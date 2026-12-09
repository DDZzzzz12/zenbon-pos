package org.example.project.features.voucher.data.service

import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import org.example.project.db.Transactor
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.slf4j.LoggerFactory

/**
 * Hands out voucher numbers `G<year>-<nnnn>`: the count of vouchers created in the clock's calendar year
 * plus one, held in the in-process [VoucherNumberTracker] from [reserve] until [release].
 *
 * Gapless: a sale that fails inserts no voucher and releases its number, so the next sale gets it again.
 * Unique within one server process: a second sale that reads the same count finds the number reserved and
 * retries with a growing back-off until the first sale has inserted its voucher. The unique index on
 * `voucher_number` is the backstop across processes. No database lock is taken: the number must stay
 * reserved across the bill transaction and the TSE call, which no transaction-scoped lock can span. Each
 * count runs in its own short read transaction; the back-off waits outside any transaction.
 */
class VoucherNumberAllocator(
    private val vouchers: VoucherRepository,
    private val tx: Transactor,
    private val now: () -> LocalDateTime,
) {
    private val logger = LoggerFactory.getLogger(VoucherNumberAllocator::class.java)

    /** Reserves the next free voucher number of the clock's year; fails after [MAX_ATTEMPTS] contended attempts. */
    suspend fun reserve(): String {
        val year = now().year
        val from = LocalDateTime(year, 1, 1, 0, 0, 0, 0)
        val until = LocalDateTime(year + 1, 1, 1, 0, 0, 0, 0)

        for (attempt in 1..MAX_ATTEMPTS) {
            val count = tx.run { vouchers.countCreatedBetween(from, until) }
            val voucherNumber = "G%s-%04d".format(year.toString(), count + 1)

            if (VoucherNumberTracker.reserve(voucherNumber)) {
                logger.info("Successfully generated and reserved voucher number: $voucherNumber (attempt $attempt)")
                return voucherNumber
            }

            logger.warn("Voucher number $voucherNumber already reserved by concurrent transaction, retrying... (attempt $attempt)")
            delay(BACKOFF_STEP_MS * attempt)
        }

        throw IllegalStateException(
            "Failed to generate unique voucher number after $MAX_ATTEMPTS attempts. " +
                "This indicates high concurrent load or a system issue. " +
                "Current pending reservations: ${VoucherNumberTracker.getPendingCount()}",
        )
    }

    /** Gives [voucherNumber] back to the tracker, whether or not its voucher was inserted. */
    fun release(voucherNumber: String) = VoucherNumberTracker.release(voucherNumber)

    private companion object {
        const val MAX_ATTEMPTS = 10
        const val BACKOFF_STEP_MS = 50L
    }
}
