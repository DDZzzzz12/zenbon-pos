package org.example.project.features.tse.findings

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.tse.findings.TseTanrRepository.Companion.bySerial
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.test.assertEquals

/**
 * Behaviour [TseTanrRepository] must show on every engine. Subclasses supply a fresh, empty database with
 * the fiscal schema per test through [newEngine]. `tse_transaction` rows are seeded with raw SQL, in an
 * order that is neither TANR nor serial order, so the id order of [TseTanrRepository.rows] is visible.
 */
abstract class TseTanrRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newRepository(engine: DatabaseEngine): TseTanrRepository = TseTanrRepository(engine)

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: TseTanrRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run(block = block) }

    private fun seed(
        hex: String?,
        serialNumber: String?,
        tanr: Long?,
        mode: String = "NORMAL",
        startTime: LocalDateTime? = AT,
        clientId: String? = CLIENT,
    ) = runBlocking {
        engine.transactor.run(write = true) {
            engine.driver.execute(
                null,
                "INSERT INTO tse_transaction (tse_serial_hex, tse_serial_number, transaction_number, start_time, client_id, tse_mode) " +
                    "VALUES (${hex.literal()}, ${serialNumber.literal()}, ${tanr ?: "NULL"}, " +
                    "${startTime?.let { LocalDateTimeTextAdapter.encode(it) }.literal()}, ${clientId.literal()}, '$mode')",
                0,
            )
        }
    }

    private fun String?.literal(): String = if (this == null) "NULL" else "'$this'"

    @Test
    fun `only NORMAL rows with a transaction number are returned`() {
        seed(SERIAL, SERIAL, tanr = 5)
        seed(SERIAL, SERIAL, tanr = 2, mode = "SIMULATION")
        seed(SERIAL, SERIAL, tanr = null)
        seed(SERIAL, SERIAL, tanr = 1, startTime = null, clientId = null)

        assertEquals(
            listOf(TanrRow(SERIAL, 5, AT, CLIENT), TanrRow(SERIAL, 1, null, null)),
            read { repository.rows() },
        )
    }

    @Test
    fun `the hex serial falls back to the normalised serial number, upper-cased`() {
        val base64 = Base64.getEncoder().encodeToString(ByteArray(32) { 0xAA.toByte() })
        seed(hex = null, serialNumber = base64, tanr = 1)
        seed(hex = SERIAL.lowercase(), serialNumber = "ignored", tanr = 2)
        seed(hex = null, serialNumber = OTHER.lowercase(), tanr = 3)
        seed(hex = null, serialNumber = "kasse-1", tanr = 4)

        assertEquals(
            listOf("AA".repeat(32) to 1L, SERIAL to 2L, OTHER to 3L, "KASSE-1" to 4L),
            read { repository.rows() }.map { it.serialHex to it.tanr },
        )
    }

    @Test
    fun `rows without any serial are dropped`() {
        seed(hex = null, serialNumber = null, tanr = 1)
        seed(hex = "", serialNumber = SERIAL, tanr = 2)
        seed(hex = SERIAL, serialNumber = SERIAL, tanr = 3)

        assertEquals(listOf(TanrRow(SERIAL, 3, AT, CLIENT)), read { repository.rows() })
    }

    @Test
    fun `bySerial groups TANRs per device`() {
        seed(OTHER, OTHER, tanr = 1)
        seed(SERIAL, SERIAL, tanr = 2)
        seed(SERIAL, SERIAL, tanr = 1)
        seed(OTHER, OTHER, tanr = 9, mode = "SIMULATION")

        val expected = mapOf(OTHER to setOf(1L), SERIAL to setOf(2L, 1L))
        assertEquals(expected, read { repository.knownTanrsBySerial() })
        assertEquals(expected, read { repository.rows() }.bySerial())
    }

    private companion object {
        val SERIAL = "2D2F88FBC30BBC9ACEB75C28E212105996786C7A0A08B2C6CF74306EDC75EC48"
        val OTHER = "AB".repeat(32)
        val AT: LocalDateTime = LocalDateTime.parse("2026-09-21T11:00:00.250000")
        const val CLIENT = "kasse-1"
    }
}
