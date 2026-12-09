package org.example.project.features.tse

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.domain.models.NewTseTransaction
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionResult
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [TseTransactionRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database with
 * the fiscal schema per test through [newEngine]. Fixture rows are inserted with raw SQL or through the repository;
 * every call runs inside the engine's own transaction, as the signer and the ecr and accounting readers run it.
 */
abstract class TseTransactionRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newRepository(engine: DatabaseEngine): TseTransactionRepository = TseTransactionRepositoryImpl(engine)

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: TseTransactionRepository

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

    protected fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    protected fun execute(sql: String) = inTransaction { engine.driver.execute(null, sql, 0) }

    private fun find(id: Long) = inTransaction { repository.findById(id) }

    private fun String?.literal(): String = if (this == null) "NULL" else "'$this'"

    private fun LocalDateTime?.literal(): String = this?.let { LocalDateTimeTextAdapter.encode(it) }.literal()

    /** A row of Vorgang ([referenceId], [entityType]) in [state], with no other column set. */
    private fun row(
        id: Long,
        referenceId: String?,
        entityType: String?,
        state: TseTransactionState,
    ) = execute(
        "INSERT INTO tse_transaction (id, reference_id, entity_type, tse_mode, \"state\") " +
            "VALUES ($id, ${referenceId.literal()}, ${entityType.literal()}, 'NORMAL', '${state.name}')",
    )

    protected fun newTransaction(
        referenceId: String? = "79",
        entityType: String? = "BILL",
        transactionNumber: Long = 100,
        serial: String? = SERIAL_BASE64,
        tseMode: TseMode = TseMode.NORMAL,
        state: TseTransactionState = TseTransactionState.STARTED,
        logTimeFormat: String? = null,
    ) = NewTseTransaction(
        tseSerialNumber = serial,
        transactionNumber = transactionNumber,
        processType = "Kassenbeleg-V1",
        processDataHash = null,
        signature = null,
        startTime = START,
        clientId = "TER-008",
        tseMode = tseMode,
        tseStartTimestamp = 1_777_942_923,
        referenceId = referenceId,
        entityType = entityType,
        state = state,
        logTimeFormat = logTimeFormat,
    )

    // --- reads (moved from the Task-2 reader contract) ---

    @Test
    fun `findById returns every column as stored`() {
        execute(
            "INSERT INTO tse_transaction (id, tse_serial_number, tse_serial_hex, transaction_number, process_type, " +
                "process_data_hash, signature, start_time, end_time, client_id, tse_mode, reference_id, entity_type, " +
                "exported_file_reference, tse_timestamp, tse_start_timestamp, signature_counter, signature_algorithm, " +
                "log_time_format, public_key, certificate, \"state\", superseded_by_id) VALUES (" +
                "7, 'LS+I+8MLvJrOt1wo4hIQWZZ4bHoKCLLGz3Qwbtx17Eg=', '2D2F88FBC30BBC9A', 4711, 'Kassenbeleg-V1', " +
                "'Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar', 'c2ln', ${START.literal()}, ${END.literal()}, 'TERM-1', " +
                "'NORMAL', '42', 'BILL', 'export-2026-09.tar', 1777942924, 1777942923, 9131, 'ecdsa-plain-SHA384', " +
                "'unixTime', 'cHVi', 'Y2VydA==', 'SUPERSEDED', 8)",
        )

        assertEquals(
            TseTransactionRecord(
                id = 7,
                tseSerialNumber = "LS+I+8MLvJrOt1wo4hIQWZZ4bHoKCLLGz3Qwbtx17Eg=",
                tseSerialHex = "2D2F88FBC30BBC9A",
                transactionNumber = 4711,
                processType = "Kassenbeleg-V1",
                processDataHash = "Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar",
                signature = "c2ln",
                startTime = START,
                endTime = END,
                clientId = "TERM-1",
                tseMode = TseMode.NORMAL,
                referenceId = "42",
                entityType = "BILL",
                exportedFileReference = "export-2026-09.tar",
                tseTimestamp = 1_777_942_924,
                tseStartTimestamp = 1_777_942_923,
                signatureCounter = 9131,
                signatureAlgorithm = "ecdsa-plain-SHA384",
                logTimeFormat = "unixTime",
                publicKey = "cHVi",
                certificate = "Y2VydA==",
                state = TseTransactionState.SUPERSEDED,
                supersededById = 8,
            ),
            find(7),
        )
    }

    @Test
    fun `findById of an unknown id is null`() {
        execute("INSERT INTO tse_transaction (id) VALUES (1)")

        assertNull(find(2))
    }

    @Test
    fun `findByIds returns the stored rows and skips unknown ids`() {
        execute("INSERT INTO tse_transaction (id, reference_id, entity_type) VALUES (1, '41', 'KASSENBUCH')")
        execute("INSERT INTO tse_transaction (id, reference_id, entity_type) VALUES (3, '43', 'KASSENBUCH')")

        val found = inTransaction { repository.findByIds(listOf(3, 1, 2, 3)) }

        assertEquals(setOf(1L, 3L), found.keys)
        assertEquals(find(1), found[1])
        assertEquals(find(3), found[3])
        assertTrue(inTransaction { repository.findByIds(emptyList()) }.isEmpty())
    }

    @Test
    fun `findByIds over 501 ids reads every chunk`() {
        execute("INSERT INTO tse_transaction (id) VALUES (5)")
        execute("INSERT INTO tse_transaction (id) VALUES (600)")

        // 502 ids: 600 and 5 land in the second chunk.
        val found = inTransaction { repository.findByIds((100L..600L).toList() + listOf(5L)) }

        assertEquals(setOf(5L, 600L), found.keys)
    }

    @Test
    fun `nullable columns come back null`() {
        execute("INSERT INTO tse_transaction (id, tse_mode, \"state\") VALUES (3, 'SIMULATION', 'STARTED')")

        assertEquals(
            TseTransactionRecord(
                id = 3,
                tseSerialNumber = null,
                tseSerialHex = null,
                transactionNumber = null,
                processType = null,
                processDataHash = null,
                signature = null,
                startTime = null,
                endTime = null,
                clientId = null,
                tseMode = TseMode.SIMULATION,
                referenceId = null,
                entityType = null,
                exportedFileReference = null,
                tseTimestamp = null,
                tseStartTimestamp = null,
                signatureCounter = null,
                signatureAlgorithm = null,
                logTimeFormat = null,
                publicKey = null,
                certificate = null,
                state = TseTransactionState.STARTED,
                supersededById = null,
            ),
            find(3),
        )
    }

    @Test
    fun `the column defaults read as SIMULATION and FINISHED`() {
        execute("INSERT INTO tse_transaction (id) VALUES (4)")

        val record = find(4)
        assertEquals(TseMode.SIMULATION, record?.tseMode)
        assertEquals(TseTransactionState.FINISHED, record?.state)
    }

    @Test
    fun `a sub-second start_time round-trips`() {
        val start = LocalDateTime.parse("2026-09-19T00:23:17.120450")
        execute("INSERT INTO tse_transaction (id, start_time) VALUES (5, ${start.literal()})")

        assertEquals(start, find(5)?.startTime)
    }

    // --- writes ---

    @Test
    fun `insert stores the serial as hex in both columns in NORMAL mode`() {
        val inserted = inTransaction { repository.insert(newTransaction()) }

        assertEquals(SERIAL_HEX, inserted.tseSerialNumber)
        assertEquals(SERIAL_HEX, inserted.tseSerialHex)
        assertEquals(TseMode.NORMAL, inserted.tseMode)
        assertEquals(100L, inserted.transactionNumber)
        assertEquals("Kassenbeleg-V1", inserted.processType)
        assertEquals(START, inserted.startTime)
        assertEquals("TER-008", inserted.clientId)
        assertEquals(1_777_942_923L, inserted.tseStartTimestamp)
        assertEquals("79", inserted.referenceId)
        assertEquals("BILL", inserted.entityType)
        assertNull(inserted.endTime)
        assertNull(inserted.signature)
        assertNull(inserted.supersededById)
        assertEquals(inserted, find(inserted.id))
    }

    @Test
    fun `a SIMULATION insert keeps tse_serial_hex null and the raw serial`() {
        val inserted = inTransaction { repository.insert(newTransaction(serial = "SIM-TSE-001", tseMode = TseMode.SIMULATION)) }

        assertEquals("SIM-TSE-001", inserted.tseSerialNumber)
        assertNull(inserted.tseSerialHex)
        assertEquals(TseMode.SIMULATION, inserted.tseMode)
    }

    @Test
    fun `insert carries state and log_time_format`() {
        val started = inTransaction { repository.insert(newTransaction(state = TseTransactionState.STARTED, logTimeFormat = "unixTime")) }
        val finished =
            inTransaction {
                repository.insert(
                    newTransaction(referenceId = "80", transactionNumber = 101, state = TseTransactionState.FINISHED, logTimeFormat = null),
                )
            }

        assertEquals(TseTransactionState.STARTED, find(started.id)?.state)
        assertEquals("unixTime", find(started.id)?.logTimeFormat)
        assertEquals(TseTransactionState.FINISHED, find(finished.id)?.state)
        assertNull(find(finished.id)?.logTimeFormat)
    }

    @Test
    fun `findCurrentByReference is the newest non-superseded row of that Vorgang`() {
        row(1, "42", "BILL", TseTransactionState.SUPERSEDED)
        row(2, "42", "BILL", TseTransactionState.STARTED)
        row(3, "42", "BILL", TseTransactionState.SUPERSEDED)
        row(4, "43", "BILL", TseTransactionState.FINISHED)

        assertEquals(2L, inTransaction { repository.findCurrentByReference("42", "BILL") }?.id)
        assertNull(inTransaction { repository.findCurrentByReference("44", "BILL") })
    }

    @Test
    fun `findCurrentByReference ignores another entity type`() {
        row(1, "42", "ORDER", TseTransactionState.FINISHED)

        assertNull(inTransaction { repository.findCurrentByReference("42", "BILL") })

        row(2, "42", "BILL", TseTransactionState.STARTED)
        assertEquals(2L, inTransaction { repository.findCurrentByReference("42", "BILL") }?.id)
        assertEquals(1L, inTransaction { repository.findCurrentByReference("42", "ORDER") }?.id)
    }

    @Test
    fun `findLegacySigned needs a null entity type, a signature, the process type and the exact data, oldest first`() {
        fun legacy(
            id: Long,
            entityType: String?,
            signature: String?,
            processType: String,
            data: String,
        ) = execute(
            "INSERT INTO tse_transaction (id, reference_id, entity_type, signature, process_type, process_data_hash) " +
                "VALUES ($id, '42', ${entityType.literal()}, ${signature.literal()}, '$processType', '$data')",
        )
        legacy(1, "BILL", "c2ln", "Kassenbeleg-V1", DATA)
        legacy(2, null, null, "Kassenbeleg-V1", DATA)
        legacy(3, null, "c2ln", "Bestellung-V1", DATA)
        legacy(4, null, "c2ln", "Kassenbeleg-V1", "$DATA;other")
        legacy(5, null, "c2ln", "Kassenbeleg-V1", DATA)
        legacy(6, null, "c2ln", "Kassenbeleg-V1", DATA)

        assertEquals(5L, inTransaction { repository.findLegacySigned("42", "Kassenbeleg-V1", DATA) }?.id)
        assertNull(inTransaction { repository.findLegacySigned("43", "Kassenbeleg-V1", DATA) })
        assertNull(inTransaction { repository.findLegacySigned("42", "AVSonstige", DATA) })
    }

    @Test
    fun `markSuperseded then linkReplacement`() {
        row(1, "42", "BILL", TseTransactionState.STARTED)

        assertTrue(inTransaction { repository.markSuperseded(1) })
        inTransaction { repository.linkReplacement(1, 99) }

        val record = find(1)
        assertEquals(TseTransactionState.SUPERSEDED, record?.state)
        assertEquals(99L, record?.supersededById)
        assertFalse(inTransaction { repository.markSuperseded(2) })
    }

    @Test
    fun `recordResult keeps every column whose result field is null`() {
        execute(
            "INSERT INTO tse_transaction (id, process_data_hash, signature, end_time, exported_file_reference, tse_timestamp, " +
                "signature_counter, signature_algorithm, public_key, certificate, \"state\", log_time_format) VALUES (" +
                "1, 'old-data', 'old-sig', ${END.literal()}, 'old.tar', 11, 12, 'old-alg', 'old-pub', 'old-cert', 'STARTED', 'unixTime')",
        )
        val before = find(1)!!

        val partial = inTransaction { repository.recordResult(1, TseTransactionResult(signature = "new-sig")) }

        assertEquals(before.copy(signature = "new-sig"), partial)
        assertEquals(partial, find(1))

        val full =
            inTransaction {
                repository.recordResult(
                    1,
                    TseTransactionResult(
                        processDataHash = "new-data",
                        signature = "sig-2",
                        endTime = END_2,
                        exportedFileReference = "new.tar",
                        tseTimestamp = 21,
                        signatureCounter = 22,
                        signatureAlgorithm = "new-alg",
                        publicKey = "new-pub",
                        certificate = "new-cert",
                        state = TseTransactionState.FINISHED,
                    ),
                )
            }

        assertEquals(
            before.copy(
                processDataHash = "new-data",
                signature = "sig-2",
                endTime = END_2,
                exportedFileReference = "new.tar",
                tseTimestamp = 21,
                signatureCounter = 22,
                signatureAlgorithm = "new-alg",
                publicKey = "new-pub",
                certificate = "new-cert",
                state = TseTransactionState.FINISHED,
            ),
            full,
        )
        assertEquals(full, find(1))
    }

    @Test
    fun `recordResult of an unknown id is null`() {
        assertNull(inTransaction { repository.recordResult(1, TseTransactionResult(signature = "sig")) })
        assertNull(find(1))
    }

    @Test
    fun `findCompleted pages completed rows by id`() {
        for (id in 1L..5L) {
            val end = if (id == 3L) null else END
            execute("INSERT INTO tse_transaction (id, end_time) VALUES ($id, ${end.literal()})")
        }

        val pages = (0..2).map { page -> inTransaction { repository.findCompleted(limit = 2, offset = page * 2) }.map { it.id } }

        assertCompletedPages(pages)
    }

    // --- the DSFinV-K export's superseded rows ---

    /**
     * Replaced Vorgänge, inserted out of id order (serials null, so two rows may share a TANR):
     *
     * | id | reference | type       | state      | TANR | superseded_by_id |
     * |----|-----------|------------|------------|------|------------------|
     * | 30 | 1         | BILL       | SUPERSEDED | 200  | 31               |
     * | 31 | 1         | BILL       | FINISHED   | 201  | -                |
     * | 20 | 2         | BILL       | SUPERSEDED | 150  | 32               |
     * | 10 | 2         | BILL       | SUPERSEDED | 150  | 32               |
     * | 32 | 2         | BILL       | FINISHED   | 202  | -                |
     * | 40 | 2         | KASSENBUCH | SUPERSEDED | 100  | - (never linked) |
     * | 50 | 3         | BILL       | STARTED    | 300  | 31 (not superseded) |
     * | 60 | 1         | ORDER      | SUPERSEDED | -    | 31               |
     * | 70 | 9         | BILL       | SUPERSEDED | 50   | 99               |
     */
    private fun seedSuperseded() {
        fun tx(
            id: Long,
            reference: String,
            type: String,
            state: TseTransactionState,
            tanr: Long?,
            supersededBy: Long?,
        ) = execute(
            "INSERT INTO tse_transaction (id, reference_id, entity_type, tse_mode, \"state\", transaction_number, " +
                "superseded_by_id) VALUES ($id, '$reference', '$type', 'NORMAL', '${state.name}', ${tanr ?: "NULL"}, " +
                "${supersededBy ?: "NULL"})",
        )
        tx(30, "1", "BILL", TseTransactionState.SUPERSEDED, 200, 31)
        tx(31, "1", "BILL", TseTransactionState.FINISHED, 201, null)
        tx(20, "2", "BILL", TseTransactionState.SUPERSEDED, 150, 32)
        tx(10, "2", "BILL", TseTransactionState.SUPERSEDED, 150, 32)
        tx(32, "2", "BILL", TseTransactionState.FINISHED, 202, null)
        tx(40, "2", "KASSENBUCH", TseTransactionState.SUPERSEDED, 100, null)
        tx(50, "3", "BILL", TseTransactionState.STARTED, 300, 31)
        tx(60, "1", "ORDER", TseTransactionState.SUPERSEDED, null, 31)
        tx(70, "9", "BILL", TseTransactionState.SUPERSEDED, 50, 99)
        // Rewrite the lowest row last, so a heap scan on Postgres does not return id order by accident.
        execute("UPDATE tse_transaction SET client_id = client_id WHERE id = 10")
    }

    @Test
    fun `supersededLinkedTo returns only SUPERSEDED rows, chunked past 500, id order`() {
        seedSuperseded()

        assertEquals(listOf(10L, 20L, 30L, 60L), inTransaction { repository.supersededLinkedTo(listOf(32L, 31L)) }.map { it.id })
        assertEquals(
            listOf(10L, 20L, 30L, 60L, 70L),
            inTransaction { repository.supersededLinkedTo(listOf(99L) + (1000L until 1600L) + listOf(31L, 32L, 31L)) }.map { it.id },
            "chunked, merged in id order, repeated ids once",
        )
        assertEquals(emptyList(), inTransaction { repository.supersededLinkedTo(listOf(30L, 40L)) })
        assertEquals(emptyList(), inTransaction { repository.supersededLinkedTo(emptyList()) })
        assertEquals(find(30), inTransaction { repository.supersededLinkedTo(listOf(31L)) }.first { it.id == 30L }, "the full record")
    }

    @Test
    fun `supersededByReference returns only SUPERSEDED rows, chunked past 500, TANR then id`() {
        seedSuperseded()

        assertEquals(
            listOf(10L, 20L, 30L),
            inTransaction { repository.supersededByReference(listOf("BILL"), listOf("1", "2", "3")) }.map { it.id },
            "TANR 150 twice: the lower id first; 50 is STARTED",
        )
        assertEquals(
            listOf(60L, 40L, 10L, 20L, 30L),
            inTransaction { repository.supersededByReference(listOf("BILL", "ORDER", "KASSENBUCH"), listOf("2", "1")) }.map { it.id },
            "a row without a TANR first, as Kotlin's sortedBy orders a null",
        )
        assertEquals(
            listOf(60L, 40L, 10L, 20L, 30L),
            inTransaction {
                repository.supersededByReference(
                    listOf("ORDER", "BILL", "KASSENBUCH"),
                    listOf("1") + (1000 until 1600).map { it.toString() } + listOf("2", "1"),
                )
            }.map { it.id },
            "chunked: the rows of \"1\" come from the first chunk, those of \"2\" from the last, merged in TANR order",
        )
        assertEquals(emptyList(), inTransaction { repository.supersededByReference(listOf("KASSENBUCH"), listOf("1")) })
        assertEquals(emptyList(), inTransaction { repository.supersededByReference(emptyList(), listOf("1")) })
        assertEquals(emptyList(), inTransaction { repository.supersededByReference(listOf("BILL"), emptyList()) })
        assertEquals(find(40), inTransaction { repository.supersededByReference(listOf("KASSENBUCH"), listOf("2")) }.single())
    }

    /** The pages of `findCompleted(2, 0/2/4)` over completed rows 1, 2, 4 and 5. Their order is new: by id. */
    protected open fun assertCompletedPages(pages: List<List<Long>>) {
        assertEquals(listOf(listOf(1L, 2L), listOf(4L, 5L), emptyList()), pages)
    }

    protected companion object {
        const val SERIAL_BASE64 = "LS+I+8MLvJrOt1wo4hIQWZZ4bHoKCLLGz3Qwbtx17Eg="
        const val SERIAL_HEX = "2D2F88FBC30BBC9ACEB75C28E212105996786C7A0A08B2C6CF74306EDC75EC48"
        const val DATA = "Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar"
        val START: LocalDateTime = LocalDateTime.parse("2026-09-19T00:23:17.123456")
        val END: LocalDateTime = LocalDateTime.parse("2026-09-19T00:23:18")
        val END_2: LocalDateTime = LocalDateTime.parse("2026-09-19T00:24:01.5")
    }
}
