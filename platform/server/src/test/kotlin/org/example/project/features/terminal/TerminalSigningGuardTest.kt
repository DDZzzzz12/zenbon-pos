package org.example.project.features.terminal

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.features.terminal.domain.models.TerminalBinding
import org.example.project.features.terminal.domain.models.TerminalRecord
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.terminal.domain.requireSigningTerminal
import org.example.project.features.terminal.domain.resolveSigningClientId
import org.example.project.infrastructure.errors.PosException
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The `mode` argument is irrelevant to every case here — all three reject before a terminal is ever
 * resolved, so `assertMaySign` is never reached. `TseMode.NORMAL` is passed as the strictest value
 * so that a future change which accidentally moved the assertion *earlier* would surface here.
 *
 * The assertion half of the unified guard (Stage 4b) is covered by `UnifiedSigningGuardTest` and by
 * `TransactionSigningGuard`'s own tests; the record cases at the end check that a resolved
 * [TerminalRecord] goes through it.
 */
@DisplayName("requireSigningTerminal")
class TerminalSigningGuardTest {
    /**
     * Stub that fails loudly if the DB is touched. The guard must reject
     * non-terminal device ids WITHOUT calling [findByDeviceId], so those cases
     * never reach the repository; the 404 case configures a null return.
     */
    private class StubTerminalRepository(
        private val findResult: TerminalRecord? = null,
        private val onFind: () -> TerminalRecord? = { findResult },
    ) : TerminalRepository {
        override fun findByDeviceId(deviceId: String): TerminalRecord? = onFind()

        override fun findById(id: Long): TerminalRecord? = throw NotImplementedError()

        override fun findByDeviceTokenHash(deviceTokenHash: String): TerminalRecord? = throw NotImplementedError()

        override fun getAll(): List<TerminalRecord> = throw NotImplementedError()

        override fun getActive(): List<TerminalRecord> = throw NotImplementedError()

        override fun findBoundBrowserTerminals(): List<TerminalRecord> = throw NotImplementedError()

        override fun findClientIdsByDeviceIds(deviceIds: List<String>): Map<String, String> = throw NotImplementedError()

        override fun create(
            deviceId: String,
            model: String?,
            brand: String?,
            serialNr: String?,
            swVersion: String?,
        ): TerminalRecord = throw NotImplementedError()

        override fun createUnbound(
            name: String?,
            role: String,
            fiscal: Boolean,
        ): TerminalRecord = throw NotImplementedError()

        override fun update(
            id: Long,
            model: String?,
            brand: String?,
            serialNr: String?,
            swVersion: String?,
        ): TerminalRecord? = throw NotImplementedError()

        override fun updateLastSeen(deviceId: String) = throw NotImplementedError()

        override fun deactivate(terminalId: Long) = throw NotImplementedError()

        override fun reactivate(terminalId: Long) = throw NotImplementedError()

        override fun getNextTerminalNumber(): Int = throw NotImplementedError()

        override fun updateDetails(
            id: Long,
            name: String?,
            location: String?,
            role: String?,
        ): Unit = throw NotImplementedError()

        override fun bindDevice(
            id: Long,
            binding: TerminalBinding,
        ): TerminalRecord = throw NotImplementedError()

        override fun clearBinding(id: Long) = throw NotImplementedError()

        override fun setTseClientRegistered(
            id: Long,
            registered: Boolean,
        ) = throw NotImplementedError()

        override fun clearAllTseClientRegistered(): Int = throw NotImplementedError()
    }

    @Test
    fun `rejects wasm admin device with 403 without hitting the database`() {
        val repo = StubTerminalRepository(onFind = { error("findByDeviceId must not be called") })
        val ex = assertFailsWith<PosException> { requireSigningTerminal(repo, "admin-web-abc123", TseMode.NORMAL) }
        assertEquals(PosErrorCode.AUTH_FORBIDDEN, ex.code)
        assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
    }

    @Test
    fun `defers the unknown login fallback to terminal lookup (404 when unregistered)`() {
        // "unknown" is the default when a client sends no device header; a terminal
        // may legitimately be registered under it, so the guard must NOT hard-reject.
        val repo = StubTerminalRepository(findResult = null)
        val ex = assertFailsWith<PosException> { requireSigningTerminal(repo, "unknown", TseMode.NORMAL) }
        assertEquals(PosErrorCode.CARD_TERMINAL_NOT_FOUND, ex.code)
    }

    @Test
    fun `returns 404 when a plausible device id has no registered terminal`() {
        val repo = StubTerminalRepository(findResult = null)
        val ex = assertFailsWith<PosException> { requireSigningTerminal(repo, "real-till-01", TseMode.NORMAL) }
        assertEquals(PosErrorCode.CARD_TERMINAL_NOT_FOUND, ex.code)
        assertEquals(HttpStatusCode.NotFound, ex.httpStatus)
    }

    @Test
    fun `the not-a-till refusal says so, for an unregistered device exactly as for admin-web`() {
        val repo = StubTerminalRepository(findResult = null)
        val unregistered = assertFailsWith<PosException> { requireSigningTerminal(repo, "qa-admin", TseMode.NORMAL) }
        val adminWeb = assertFailsWith<PosException> { requireSigningTerminal(repo, "admin-web-abc", TseMode.NORMAL) }
        assertEquals(
            "Client 'qa-admin' is not a registered POS terminal and cannot perform fiscal (TSE) operations",
            unregistered.message,
        )
        assertEquals(
            "Client 'admin-web-abc' is not a registered POS terminal and cannot perform fiscal (TSE) operations",
            adminWeb.message,
        )
    }

    @Test
    fun `a registered fit till is returned, an unfit one is refused by assertMaySign`() {
        val fit = terminalRecord()
        assertEquals(fit, requireSigningTerminal(StubTerminalRepository(findResult = fit), "device-1", TseMode.NORMAL))

        val inactive = StubTerminalRepository(findResult = terminalRecord(isActive = false))
        val ex = assertFailsWith<PosException> { requireSigningTerminal(inactive, "device-1", TseMode.NORMAL) }
        assertEquals(PosErrorCode.VALIDATION_FAILED, ex.code)
        assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
        assertEquals("Terminal TER-001 is deactivated", ex.message)

        val unregistered = StubTerminalRepository(findResult = terminalRecord(tseClientRegistered = false))
        val notRegistered = assertFailsWith<PosException> { requireSigningTerminal(unregistered, "device-1", TseMode.NORMAL) }
        assertEquals(PosErrorCode.TERMINAL_NOT_TSE_REGISTERED, notRegistered.code)
        assertEquals(HttpStatusCode.FailedDependency, notRegistered.httpStatus)
    }

    @Test
    fun `resolveSigningClientId gives a registered till its own id and an unknown device the stand-in when DISABLED`() {
        assertEquals("TER-007", resolveSigningClientId(StubTerminalRepository(findResult = terminalRecord("TER-007")), "device-1", TseMode.NORMAL))
        assertEquals("TSE-DISABLED", resolveSigningClientId(StubTerminalRepository(findResult = null), "unknown", TseMode.DISABLED))
    }
}
