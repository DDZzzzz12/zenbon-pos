package org.example.project.utils.formatter

import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.domain.models.NewTseTransaction
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.tseTransactionRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * R2-5: TR-03153-1 §9.3.2 allows only the hex string for identifying and assigning a TSE, so a
 * Base64 serial is not an identity at all. Every new NORMAL row carries hex in both columns (a
 * SIMULATION row has no device and no hex serial), and a row
 * written before V82 still resolves to hex through `serialHex()`.
 *
 * On TestDb since step 5 S4j: rows go through the production `TseTransactionRepositoryImpl` on the test's engine; the
 * "written without the hex column" rows are row-builder writes (the shape no repository writes), read back as records.
 */
@Tag("testdb")
class TseSerialHexTest {
    private lateinit var db: TestDbScope
    private val repository by lazy { TseTransactionRepositoryImpl(db.engine) }

    @BeforeEach fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach fun teardown() = db.close()

    private fun insert(
        serial: String,
        number: Long,
        mode: TseMode,
        signature: String?,
    ): TseTransactionRecord =
        db.seed.write {
            repository.insert(
                NewTseTransaction(
                    tseSerialNumber = serial,
                    transactionNumber = number,
                    processType = "Kassenbeleg-V1",
                    processDataHash = null,
                    signature = signature,
                    startTime = null,
                    clientId = "TER-008",
                    tseMode = mode,
                    tseStartTimestamp = null,
                    referenceId = null,
                    entityType = null,
                    state = TseTransactionState.FINISHED,
                    logTimeFormat = null,
                ),
            )
        }

    private fun stored(id: Long): Map<String, Any?> = db.sql.rows("SELECT tse_serial_number, tse_serial_hex FROM tse_transaction WHERE id = ?", id).single()

    private fun record(id: Long): TseTransactionRecord = db.seed.read { repository.findById(id) }!!

    @Test
    fun `every new row stores the hex serial in both columns`() {
        val row = insert(BASE64_SERIAL, 1L, TseMode.NORMAL, signature = null)
        assertEquals(HEX_SERIAL, stored(row.id)["tse_serial_number"])
        assertEquals(HEX_SERIAL, stored(row.id)["tse_serial_hex"])
    }

    @Test
    fun `a simulated serial survives the write path unchanged`() {
        // What `generateSimulatedSignResult` actually returns: Base64("SIM-TSE-001"). It is NOT a
        // 32-byte serial, so nothing may decode it — its hex form is itself decodable as Base64,
        // and a second pass invents a serial that matches no entry of SIMULATED_SERIALS, blinding
        // the month-end no_simulated_signatures check.
        val row = insert(SIMULATED_BASE64_SERIAL, 5L, TseMode.SIMULATION, signature = "c2ln")
        val stored = stored(row.id)
        assertEquals(SIMULATED_BASE64_SERIAL, stored["tse_serial_number"])
        // No device, no hex serial (QA rt12 e): the Base64 placeholder no longer poses as one.
        assertEquals(null, stored["tse_serial_hex"])
        // Readers go through serialHex(), which falls back to the raw column: unchanged.
        assertEquals(SIMULATED_BASE64_SERIAL, record(row.id).serialHex())
    }

    @Test
    fun `normalising an already-normalised serial changes nothing`() {
        // `create` normalises, and its callers already do — so the second pass must be a no-op.
        val row = insert(TseSerialFormat.normalizeToHex(SIMULATED_BASE64_SERIAL)!!, 6L, TseMode.SIMULATION, signature = "c2ln")
        // A SIMULATION row keeps the serial only in the raw column (its hex column is null).
        assertEquals(SIMULATED_BASE64_SERIAL, stored(row.id)["tse_serial_number"])
    }

    @Test
    fun `a row written without the hex column still resolves to hex`() {
        val id = db.seed.tseTransactionRow(serial = BASE64_SERIAL, transactionNumber = 2L, tseMode = TseMode.NORMAL)
        assertEquals(HEX_SERIAL, record(id).serialHex())
    }

    @Test
    fun `the stored hex column wins over the raw one`() {
        val id = db.seed.tseTransactionRow(serial = BASE64_SERIAL, transactionNumber = 3L, tseMode = TseMode.NORMAL, serialHex = HEX_SERIAL)
        assertEquals(HEX_SERIAL, record(id).serialHex())
    }

    private companion object {
        const val BASE64_SERIAL = "LS+I+8MLvJrOt1wo4hIQWZZ4bHoKCLLGz3Qwbtx17Eg="

        /** Base64("SIM-TSE-001") — what the simulated finish returns; see SIMULATED_SERIALS. */
        const val SIMULATED_BASE64_SERIAL = "U0lNLVRTRS0wMDE="
        const val HEX_SERIAL = "2D2F88FBC30BBC9ACEB75C28E212105996786C7A0A08B2C6CF74306EDC75EC48"
    }
}
