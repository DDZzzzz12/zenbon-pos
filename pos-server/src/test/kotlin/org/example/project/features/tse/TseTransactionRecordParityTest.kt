package org.example.project.features.tse

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.builder.tse.resolvedStartLogTimeSeconds
import org.example.project.utils.builder.tse.toQrCodeDataDto
import org.example.project.utils.builder.tse.toTseQrCodeContent
import org.example.project.utils.builder.tse.toTseReceiptData
import org.example.project.utils.formatter.serialHex
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The `tse_transaction` record read through the fiscal port ([TseTransactionRepositoryImpl]) carries the row column for
 * column, and every receipt, QR and serial part the ecr readers build from it is the one built from the written values.
 * One fixture per shape the receipt/QR/serial tests use: a NORMAL row with every field, a SIMULATION row, a pre-V82
 * row (Base64 serial, no hex column) and a row the TSE returned no signature counter for.
 *
 * On TestDb (step 5 S4d): the H2 version compared the record with the `TseTransaction` entity's `toRecord()`; the
 * entity cannot run without Exposed, so the reference is now the record built from the values written (what
 * `toRecord()` gave for them, field for field), and the row is written by the row builder.
 */
@Tag("testdb")
@DisplayName("TseTransactionRecord carries the tse_transaction row it reads")
class TseTransactionRecordParityTest {
    private lateinit var db: TestDbScope

    private val reader by lazy { TseTransactionRepositoryImpl(db.engine) }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() = db.close()

    /** The row every fixture writes, as the record the H2 entity's `toRecord()` produced for it (id filled in on write). */
    private fun expected(
        mode: TseMode = TseMode.NORMAL,
        counter: Long? = 9131L,
        hex: String? = HEX_SERIAL,
    ) = TseTransactionRecord(
        id = 0L,
        tseSerialNumber = BASE64_SERIAL,
        tseSerialHex = hex,
        transactionNumber = 4711L,
        processType = "Kassenbeleg-V1",
        processDataHash = "Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar",
        signature = "c2lnbmF0dXJl",
        startTime = START,
        endTime = END,
        clientId = "TERM-PAR",
        tseMode = mode,
        referenceId = "42",
        entityType = "BILL",
        exportedFileReference = "export.tar",
        tseTimestamp = 1_777_942_924L,
        tseStartTimestamp = 1_777_942_923L,
        signatureCounter = counter,
        signatureAlgorithm = "ecdsa-plain-SHA384",
        logTimeFormat = "unixTime",
        publicKey = "cHVi",
        certificate = "Y2VydA==",
        state = TseTransactionState.FINISHED,
        supersededById = null,
    )

    /** Writes [record]'s columns (its id aside) with the row builder; the generated id. */
    private fun write(record: TseTransactionRecord): Long =
        db.seed.rows.insert(
            "tse_transaction",
            "tse_serial_number" to record.tseSerialNumber,
            "tse_serial_hex" to record.tseSerialHex,
            "transaction_number" to record.transactionNumber,
            "process_type" to record.processType,
            "process_data_hash" to record.processDataHash,
            "signature" to record.signature,
            "signature_counter" to record.signatureCounter,
            "signature_algorithm" to record.signatureAlgorithm,
            "public_key" to record.publicKey,
            "certificate" to record.certificate,
            "client_id" to record.clientId,
            "start_time" to record.startTime,
            "end_time" to record.endTime,
            "tse_start_timestamp" to record.tseStartTimestamp,
            "tse_timestamp" to record.tseTimestamp,
            "tse_mode" to record.tseMode,
            "reference_id" to record.referenceId,
            "entity_type" to record.entityType,
            "exported_file_reference" to record.exportedFileReference,
            "log_time_format" to record.logTimeFormat,
            "state" to record.state,
            "superseded_by_id" to record.supersededById,
        )

    /** Asserts the read record == [want] and that every derived part is equal; returns the record for further checks. */
    private fun assertParity(
        id: Long,
        want: TseTransactionRecord,
    ): TseTransactionRecord {
        val expected = want.copy(id = id)
        val record = assertNotNull(reader.findById(id))
        assertEquals(expected, record)
        assertEquals(expected.toTseQrCodeContent(), record.toTseQrCodeContent())
        assertEquals(expected.toTseReceiptData(), record.toTseReceiptData())
        assertEquals(expected.toQrCodeDataDto(), record.toQrCodeDataDto())
        assertEquals(expected.resolvedStartLogTimeSeconds(), record.resolvedStartLogTimeSeconds())
        assertEquals(expected.serialHex(), record.serialHex())
        return record
    }

    /** Written in one transaction and read in the next, as a bill or order read sees a committed signature. */
    private fun parityAcrossTransactions(want: TseTransactionRecord): TseTransactionRecord {
        val id = write(want)
        return db.seed.read { assertParity(id, want) }
    }

    @Test
    fun `a NORMAL row with every field`() {
        val record = parityAcrossTransactions(expected())
        assertNotNull(record.toTseQrCodeContent(), "non-vacuous: the NORMAL fixture builds a QR")
        assertNotNull(record.toTseReceiptData())
    }

    @Test
    fun `a SIMULATION row`() {
        val record = parityAcrossTransactions(expected(mode = TseMode.SIMULATION))
        assertEquals(null, record.toTseQrCodeContent())
        assertNotNull(record.toQrCodeDataDto(), "the mode guard, not a missing field, suppresses the QR")
    }

    @Test
    fun `a pre-V82 row with a Base64 serial and no hex column`() {
        val record = parityAcrossTransactions(expected(hex = null))
        assertEquals(null, record.tseSerialHex)
        assertEquals(HEX_SERIAL, record.serialHex(), "the hex serial falls back to the raw column")
    }

    @Test
    fun `a row missing its signature counter`() {
        val record = parityAcrossTransactions(expected(counter = null))
        assertEquals(null, record.toQrCodeDataDto())
    }

    @Test
    fun `a row written in the reading transaction is seen by the record read`() {
        db.seed.write {
            val id = write(expected())
            assertParity(id, expected())
        }
    }

    private companion object {
        const val BASE64_SERIAL = "LS+I+8MLvJrOt1wo4hIQWZZ4bHoKCLLGz3Qwbtx17Eg="
        const val HEX_SERIAL = "2D2F88FBC30BBC9ACEB75C28E212105996786C7A0A08B2C6CF74306EDC75EC48"

        /** Microsecond precision, which every engine stores exactly. */
        val START: LocalDateTime = LocalDateTime.parse("2026-05-05T03:02:03.123456")
        val END: LocalDateTime = LocalDateTime.parse("2026-05-05T03:02:04.654321")
    }
}
