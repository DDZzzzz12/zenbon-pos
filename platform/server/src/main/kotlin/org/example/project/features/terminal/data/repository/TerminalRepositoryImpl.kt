package org.example.project.features.terminal.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.locks.PlatformLocks
import org.example.project.db.DatabaseEngine
import org.example.project.features.terminal.domain.models.TerminalBinding
import org.example.project.features.terminal.domain.models.TerminalRecord
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.platform.db.PlatformDatabases
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [TerminalRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 *
 * Client ids are allocated under [PlatformLocks.TERMINAL_CLIENT_ID]: the lock is taken first, then the next
 * `TER-NNN` is computed and inserted once. There is no retry on a unique violation — on PostgreSQL a failed
 * `INSERT` aborts the transaction, so a retry could never succeed there.
 */
class TerminalRepositoryImpl(
    private val engine: DatabaseEngine,
) : TerminalRepository {
    private val queries = PlatformDatabases.create(engine.driver).terminalQueries

    override fun findByDeviceId(deviceId: String): TerminalRecord? = queries.selectByDeviceId(deviceId, ::toRecord).executeAsOneOrNull()

    override fun findById(id: Long): TerminalRecord? = queries.selectById(id, ::toRecord).executeAsOneOrNull()

    override fun findByDeviceTokenHash(deviceTokenHash: String): TerminalRecord? =
        queries.selectByDeviceTokenHash(deviceTokenHash, ::toRecord).executeAsOneOrNull()

    override fun getAll(): List<TerminalRecord> = queries.selectAll(::toRecord).executeAsList()

    override fun getActive(): List<TerminalRecord> = queries.selectActive(::toRecord).executeAsList()

    override fun findBoundBrowserTerminals(): List<TerminalRecord> = queries.selectBoundBrowser(::toRecord).executeAsList()

    override fun findClientIdsByDeviceIds(deviceIds: List<String>): Map<String, String> {
        if (deviceIds.isEmpty()) return emptyMap()
        return queries
            .selectClientIdsByDeviceIds(deviceIds) { deviceId, clientId -> checkNotNull(deviceId) to clientId }
            .executeAsList()
            .toMap()
    }

    override fun create(
        deviceId: String,
        model: String?,
        brand: String?,
        serialNr: String?,
        swVersion: String?,
    ): TerminalRecord {
        val clientId = allocateClientId()
        queries.insertBound(
            deviceId = deviceId,
            clientId = clientId,
            brand = brand,
            model = model,
            serialNr = serialNr,
            swVersion = swVersion,
            now = currentTimeStamp(),
        )
        return created()
    }

    override fun createUnbound(
        name: String?,
        role: String,
        fiscal: Boolean,
    ): TerminalRecord {
        val clientId = allocateClientId()
        queries.insertUnbound(clientId = clientId, name = name ?: clientId, role = role, fiscal = fiscal, now = currentTimeStamp())
        return created()
    }

    override fun update(
        id: Long,
        model: String?,
        brand: String?,
        serialNr: String?,
        swVersion: String?,
    ): TerminalRecord? {
        val changed =
            queries
                .updateHardware(
                    model = model,
                    brand = brand,
                    serialNr = serialNr,
                    swVersion = swVersion,
                    lastSeenAt = currentTimeStamp(),
                    id = id,
                ).value
        return if (changed == 0L) null else findById(id)
    }

    override fun updateLastSeen(deviceId: String) {
        val changed = queries.updateLastSeen(lastSeenAt = currentTimeStamp(), deviceId = deviceId).value
        if (changed == 0L) throw NoSuchElementException("Terminal not found: $deviceId")
    }

    override fun deactivate(terminalId: Long) = setActive(terminalId, active = false)

    override fun reactivate(terminalId: Long) = setActive(terminalId, active = true)

    override fun getNextTerminalNumber(): Int {
        val highest =
            queries
                .selectAllClientIds()
                .executeAsList()
                .filter { it.startsWith(CLIENT_ID_PREFIX) }
                .mapNotNull { it.removePrefix(CLIENT_ID_PREFIX).toIntOrNull() }
                .maxOrNull() ?: 0
        return highest + 1
    }

    override fun updateDetails(
        id: Long,
        name: String?,
        location: String?,
        role: String?,
    ) {
        // A blank string is the back office clearing the field ('' is NULL in SQL); null is "not part of this request".
        queries.updateDetails(name = name?.trim(), location = location?.trim(), role = role, id = id)
    }

    override fun bindDevice(
        id: Long,
        binding: TerminalBinding,
    ): TerminalRecord {
        val changed =
            queries
                .bindDevice(
                    deviceId = binding.deviceId,
                    model = binding.model,
                    brand = binding.brand,
                    serialNr = binding.serialNr,
                    swVersion = binding.swVersion,
                    deviceTokenHash = binding.deviceTokenHash,
                    tokenExpiresAt = binding.tokenExpiresAt,
                    now = currentTimeStamp(),
                    clientKind = binding.clientKind.name,
                    id = id,
                ).value
        if (changed == 0L) throw notFound(id)
        return checkNotNull(findById(id)) { "Bound terminal $id not found" }
    }

    override fun clearBinding(id: Long) {
        queries.clearBinding(id)
    }

    override fun setTseClientRegistered(
        id: Long,
        registered: Boolean,
    ) {
        queries.setTseClientRegistered(registered = registered, id = id)
    }

    override fun clearAllTseClientRegistered(): Int = queries.clearAllTseClientRegistered().value.toInt()

    /** Takes the allocation lock, then names the next `TER-NNN`; the caller inserts it in the same transaction. */
    private fun allocateClientId(): String {
        engine.writeLock.lock(PlatformLocks.TERMINAL_CLIENT_ID)
        return CLIENT_ID_PREFIX + getNextTerminalNumber().toString().padStart(3, '0')
    }

    private fun created(): TerminalRecord {
        val id = engine.sql.lastInsertId()
        return checkNotNull(findById(id)) { "Created terminal $id not found" }
    }

    private fun setActive(
        terminalId: Long,
        active: Boolean,
    ) {
        // last_seen_at records device contact, not administration: an operator's click must not make a
        // never-seen terminal read "seen today" (real-TSE QA rt14).
        if (queries.setActive(active = active, id = terminalId).value == 0L) throw notFound(terminalId)
    }

    private fun notFound(id: Long) = NoSuchElementException("Terminal not found: $id")

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        deviceId: String?,
        clientId: String,
        name: String?,
        terminalBrand: String?,
        terminalModel: String?,
        terminalSerialNr: String?,
        terminalSwBrand: String,
        terminalSwVersion: String?,
        isActive: Boolean,
        tseClientRegistered: Boolean,
        role: String,
        clientKind: String,
        fiscal: Boolean,
        deviceTokenHash: String?,
        deviceTokenExpiresAt: LocalDateTime?,
        boundAt: LocalDateTime?,
        location: String?,
        displayConfig: String?,
        shopInfoId: Long?,
        registeredAt: LocalDateTime,
        lastSeenAt: LocalDateTime,
    ) = TerminalRecord(
        id = id,
        deviceId = deviceId,
        clientId = clientId,
        name = name,
        terminalBrand = terminalBrand,
        terminalModel = terminalModel,
        terminalSerialNr = terminalSerialNr,
        terminalSwBrand = terminalSwBrand,
        terminalSwVersion = terminalSwVersion,
        isActive = isActive,
        tseClientRegistered = tseClientRegistered,
        role = role,
        clientKind = clientKind,
        fiscal = fiscal,
        deviceTokenHash = deviceTokenHash,
        deviceTokenExpiresAt = deviceTokenExpiresAt,
        boundAt = boundAt,
        location = location,
        displayConfig = displayConfig,
        shopInfoId = shopInfoId,
        registeredAt = registeredAt,
        lastSeenAt = lastSeenAt,
    )

    private companion object {
        const val CLIENT_ID_PREFIX = "TER-"
    }
}
