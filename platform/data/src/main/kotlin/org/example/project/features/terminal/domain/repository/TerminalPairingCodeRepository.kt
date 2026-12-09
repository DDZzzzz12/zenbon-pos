/**
 * Repository interface for TerminalPairingCode entity operations.
 *
 * Defines the contract for pairing-code data access operations.
 * Returns plain records; services own the transaction.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.terminal.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.terminal.domain.models.TerminalPairingCodeRecord

/**
 * Interface defining terminal pairing-code repository operations.
 *
 * Defines the contract for short-lived, single-use pairing-code data access,
 * including issuance, lookup, and consumption/invalidation.
 */
interface TerminalPairingCodeRepository {
    /**
     * Creates a new pairing-code row for the terminal with id [terminalId].
     *
     * @param terminalId Id of the terminal this code will bind a device to
     * @param code The pairing code shown/entered on the device
     * @param expiresAt When this code expires and can no longer be used
     * @param adminSessionEpoch Non-null only when pairing must register a client the TSE does not list
     * @param registerTseClient Whether pairing with this code registers the terminal's TSE client
     * @return The created row
     */
    fun create(
        terminalId: Long,
        code: String,
        expiresAt: LocalDateTime,
        adminSessionEpoch: Long?,
        registerTseClient: Boolean = false,
    ): TerminalPairingCodeRecord

    /** Newest unconsumed code row for [code] (latest `created_at`, then highest id); expiry/epoch are checked by the service. */
    fun findUnconsumedByCode(code: String): TerminalPairingCodeRecord?

    /**
     * The expiry of each terminal's live (unconsumed, unexpired) pairing code.
     *
     * One query for the whole list rather than one per terminal: the back office renders this for
     * every terminal it shows, and a per-row lookup would be an N+1 on the list endpoint. Terminals
     * with no live code are absent from the map.
     */
    fun findLiveExpiryByTerminal(
        terminalIds: List<Long>,
        now: LocalDateTime,
    ): Map<Long, LocalDateTime>

    /**
     * Whether [code] currently identifies a live (unconsumed, unexpired) pairing code for ANY
     * terminal. Used at generation time to guarantee no two currently-live codes share a value,
     * so [findUnconsumedByCode]'s code -> terminal resolution stays unambiguous.
     *
     * @param code The candidate pairing code
     * @param now Current timestamp; a code expiring exactly now still counts as live
     */
    fun isCodeLive(
        code: String,
        now: LocalDateTime,
    ): Boolean

    /**
     * Marks the code [id] as consumed at [consumedAt], only if it is still unconsumed.
     *
     * @return true if this call consumed it; false if it was already consumed (or does not exist), so
     *   two concurrent redemptions of one code cannot both succeed
     */
    fun markConsumed(
        id: Long,
        consumedAt: LocalDateTime,
    ): Boolean

    /**
     * Invalidates any outstanding codes for a terminal (called on regenerate + revoke).
     *
     * @return how many codes were consumed
     */
    fun consumeAllForTerminal(
        terminalId: Long,
        consumedAt: LocalDateTime,
    ): Int
}
