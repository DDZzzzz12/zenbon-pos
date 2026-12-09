package org.example.project.features.cardTerminal.domain.repository

import org.example.project.features.cardTerminal.domain.models.CardTerminalRecord

/**
 * Data access for `card_terminal`. Returns records; an unknown id is a `null`/`false` result, never an exception (the
 * service decides what it means). Never opens a transaction; the calling service owns it. Lists are ordered by id.
 *
 * Every setter stamps `updated_at`, except [resetRuntimeState] (parity: the startup reset never did).
 */
interface CardTerminalRepository {
    fun getAll(): List<CardTerminalRecord>

    fun getById(id: Long): CardTerminalRecord?

    /** Terminals not deactivated, connected or not. */
    fun getActiveTerminals(): List<CardTerminalRecord>

    /** A new active, disconnected, idle terminal. An unknown [shopInfoId] is a foreign-key violation. */
    fun create(
        name: String,
        host: String,
        port: Int,
        password: String,
        shopInfoId: Long,
    ): CardTerminalRecord

    /** Partial update: a null argument keeps the column. `null` for an unknown id. */
    fun update(
        id: Long,
        name: String?,
        host: String?,
        port: Int?,
        password: String?,
    ): CardTerminalRecord?

    /** Soft delete (`is_active = false`); the row stays. `false` for an unknown id. */
    fun deactivate(id: Long): Boolean

    /** `false` for an unknown id. */
    fun updateConnectionState(
        id: Long,
        isConnected: Boolean,
    ): Boolean

    /**
     * Sets `is_busy` only if the terminal is idle, in one conditional UPDATE: of two concurrent claims exactly one
     * wins. `false` when the terminal is already busy or does not exist; the caller tells the two apart.
     */
    fun claimBusy(id: Long): Boolean

    /** Clears `is_busy`. `false` for an unknown id. */
    fun releaseBusy(id: Long): Boolean

    /** Partial update: a null argument keeps the column. `false` for an unknown id. */
    fun updateTerminalInfo(
        id: Long,
        terminalId: String?,
        softwareVersion: String?,
    ): Boolean

    /** Clears `is_connected` and `is_busy` on every row, leaving `updated_at`; returns the rows touched. */
    fun resetRuntimeState(): Int
}
