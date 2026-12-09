package org.example.project.service

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.asLocalDateTime
import org.example.project.testutils.seed.services.terminalService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The software version a device reports when it opens its notification stream.
 *
 * `terminal_sw_version` feeds DSFinV-K TERMINAL_SW_VERSION. It used to be written only at pairing
 * and at a till's login, so a login-less ORDER_STATION kept reporting the version it was paired
 * with forever. The closing-snapshot side of this lives in `DsfinvkKassenStammdatenSnapshotTest`.
 *
 * On TestDb; the service is the production one with its TSE admin port unused (`recordReportedSwVersion` never
 * reaches it).
 */
@Tag("testdb")
@DisplayName("TerminalService.recordReportedSwVersion")
class TerminalSwVersionReportTest {
    private lateinit var db: TestDbScope
    private val service by lazy { db.terminalService() }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private val lastSeen = LocalDateTime(2020, 1, 1, 0, 0)

    private fun seedTerminal(
        deviceId: String = "dev-till",
        swVersion: String? = "1.0.0",
    ): Long =
        db.seed.rows.insert(
            "terminals",
            "device_id" to deviceId,
            "terminal_id" to "TER-001",
            "terminal_sw_brand" to "POS-KMP",
            "terminal_sw_version" to swVersion,
            "registered_at" to lastSeen,
            "last_seen_at" to lastSeen,
        )

    private fun terminal(id: Long) =
        db.sql.rows("SELECT terminal_sw_version, last_seen_at FROM terminals WHERE id = ?", id).single().let {
            it["terminal_sw_version"] as String? to it["last_seen_at"].asLocalDateTime()
        }

    private fun report(
        deviceId: String,
        version: String?,
    ) = runBlocking { service.recordReportedSwVersion(deviceId, version) }

    @Test
    fun `a changed version is written to the bound terminal, trimmed`() {
        val id = seedTerminal(swVersion = "1.0.0")

        report("dev-till", " 1.1.0 ")

        assertEquals("1.1.0", terminal(id).first)
    }

    @Test
    fun `a terminal paired without a version gets one`() {
        val id = seedTerminal(swVersion = null)

        report("dev-till", "1.1.0")

        assertEquals("1.1.0", terminal(id).first)
    }

    @Test
    fun `an unchanged version writes nothing`() {
        val id = seedTerminal(swVersion = "1.0.0")

        report("dev-till", "1.0.0")

        assertEquals("1.0.0" to lastSeen, terminal(id), "an unchanged version must not touch the row at all")
    }

    @Test
    fun `a missing, blank or over-long version is ignored`() {
        val id = seedTerminal(swVersion = "1.0.0")

        report("dev-till", null)
        report("dev-till", "   ")
        report("dev-till", "9".repeat(51))

        assertEquals("1.0.0" to lastSeen, terminal(id))
    }

    @Test
    fun `a version of exactly the column width is accepted`() {
        val id = seedTerminal(swVersion = "1.0.0")

        report("dev-till", "9".repeat(50))

        assertEquals("9".repeat(50), terminal(id).first)
    }

    @Test
    fun `a device bound to no terminal is a no-op and does not throw`() {
        val id = seedTerminal(swVersion = "1.0.0")

        // The wasm admin console and a login without X-Device-ID ("unknown") both open the stream.
        report("admin-web-abc123", "1.1.0")
        report("unknown", "1.1.0")

        assertEquals("1.0.0" to lastSeen, terminal(id))
    }
}
