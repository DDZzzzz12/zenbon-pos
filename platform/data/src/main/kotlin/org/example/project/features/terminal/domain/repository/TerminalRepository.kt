package org.example.project.features.terminal.domain.repository

import org.example.project.features.terminal.domain.models.TerminalBinding
import org.example.project.features.terminal.domain.models.TerminalRecord

/**
 * The `terminals` table: registration, lookup and management of client devices. Returns plain
 * [TerminalRecord]s and takes ids; never opens a transaction (the caller's must be ambient). Lists are
 * ordered by id.
 */
interface TerminalRepository {
    /** The terminal bound to [deviceId], or null. */
    fun findByDeviceId(deviceId: String): TerminalRecord?

    fun findById(id: Long): TerminalRecord?

    /** The bound terminal whose stored device-token hash is [deviceTokenHash] (device-principal auth), or null. */
    fun findByDeviceTokenHash(deviceTokenHash: String): TerminalRecord?

    fun getAll(): List<TerminalRecord>

    fun getActive(): List<TerminalRecord>

    /** Terminals bound to a device whose client kind is BROWSER. */
    fun findBoundBrowserTerminals(): List<TerminalRecord>

    /**
     * `deviceId → terminal_id` for those of [deviceIds] bound to a terminal; unknown ids are absent. An
     * empty list is an empty map and runs no query.
     */
    fun findClientIdsByDeviceIds(deviceIds: List<String>): Map<String, String>

    /**
     * Registers a device-bound terminal under the next free `TER-NNN` client id: software brand
     * `POS-KMP`, active, registered and last seen now, role/fiscal/client kind at their column defaults,
     * belonging to the lowest shop id (none while no shop exists). A device id already bound is a
     * unique violation.
     */
    fun create(
        deviceId: String,
        model: String?,
        brand: String?,
        serialNr: String?,
        swVersion: String?,
    ): TerminalRecord

    /** Provisions a terminal with no device under the next free `TER-NNN` id; [name] defaults to that id. */
    fun createUnbound(
        name: String?,
        role: String,
        fiscal: Boolean,
    ): TerminalRecord

    /**
     * A device re-announcing its hardware: changes only the non-null fields, always bumps `last_seen_at`.
     * Null for an unknown id.
     */
    fun update(
        id: Long,
        model: String?,
        brand: String?,
        serialNr: String?,
        swVersion: String?,
    ): TerminalRecord?

    /** Bumps `last_seen_at` of the terminal bound to [deviceId]; [NoSuchElementException] when there is none. */
    fun updateLastSeen(deviceId: String)

    /**
     * Sets `is_active = FALSE`; [NoSuchElementException] for an unknown id. Leaves `last_seen_at` alone: it
     * records device contact, not administration (real-TSE QA rt14).
     */
    fun deactivate(terminalId: Long)

    /** Sets `is_active = TRUE`; [NoSuchElementException] for an unknown id. Leaves `last_seen_at` alone. */
    fun reactivate(terminalId: Long)

    /** One more than the highest `TER-NNN` client id (non-`TER-` and non-numeric ids ignored); 1 when none. */
    fun getNextTerminalNumber(): Int

    /**
     * The back office editing a terminal's operator-facing details. Null leaves a field unchanged; a
     * blank [name] or [location] clears it (stored NULL after trimming); [role] is written as given.
     * Separate from [update] and deliberately unable to touch `fiscal` — see `UpdateTerminalRequestDto`.
     */
    fun updateDetails(
        id: Long,
        name: String?,
        location: String?,
        role: String?,
    )

    /**
     * Binds (or rebinds) a device, overwriting any prior binding: device id, token hash and expiry,
     * `bound_at = last_seen_at = now`, active, client kind; hardware fields only when non-null.
     * [NoSuchElementException] for an unknown id.
     */
    fun bindDevice(
        id: Long,
        binding: TerminalBinding,
    ): TerminalRecord

    /** Revokes the binding: clears device id, token hash, token expiry and `bound_at` (the device needs pairing). */
    fun clearBinding(id: Long)

    fun setTseClientRegistered(
        id: Long,
        registered: Boolean,
    )

    /** Clears every terminal's TSE-registered flag (a factory reset); returns how many changed. */
    fun clearAllTseClientRegistered(): Int
}
