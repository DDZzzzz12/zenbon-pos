package org.example.project.features.update.domain.repository

import org.example.project.features.update.domain.models.UpdateCheckOutcome
import org.example.project.features.update.domain.models.UpdateSettingsEdit

/**
 * Plain data access to the single `update_settings` row. Every method runs inside the caller's
 * transaction (`UpdateSettingsServiceImpl` opens it) and never opens one itself.
 *
 * The repository never sees a plaintext token: it stores and returns the ciphertext and nonce the
 * service sealed. Every write method expects the row to exist; a write on a missing row changes nothing.
 * A fresh install has no row: the service creates it with [insertDefaultsIfAbsent] under its row lock.
 */
interface UpdateSettingsRepository {
    /** The stored row, or null on a fresh install that has none yet. */
    fun loadOrNull(): UpdateSettingsRow?

    /**
     * Inserts the row with its column defaults unless it is visible already. Not safe on its own against a
     * concurrent creator (both may miss the row and the second then fails on the primary key): the caller
     * serialises creators with a lock taken before this call.
     */
    fun insertDefaultsIfAbsent()

    /** The stored row; fails when there is none. */
    fun load(): UpdateSettingsRow

    /** Replaces the operator-editable settings; leaves the token and the last check untouched. */
    fun saveEdit(edit: UpdateSettingsEdit)

    /** Stores an already-sealed token together with its nonce and the time it was set. */
    fun storeToken(
        ciphertext: String,
        nonce: String,
    )

    /** Removes the ciphertext, the nonce and the set time together. */
    fun clearToken()

    /** Records what a check found; every field is written, nulls included. */
    fun recordCheck(outcome: UpdateCheckOutcome)

    /** Remembers where a downloaded artifact was staged, or clears it with null. */
    fun setStagedPath(path: String?)
}
