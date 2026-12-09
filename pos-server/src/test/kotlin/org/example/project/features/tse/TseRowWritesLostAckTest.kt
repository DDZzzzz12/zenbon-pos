package org.example.project.features.tse

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.error.PosErrorCode
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.data.service.TseDeviceInfoCache
import org.example.project.features.tse.data.service.TseSignRequest
import org.example.project.features.tse.domain.models.NewTseTransaction
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.count
import org.example.project.testutils.seed.fiscal.fiscal
import org.example.project.testutils.seed.fiscal.tseTransactions
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * Follow-up 6(e): `TseRowWrites` repeats a write after an SQL failure, and the failure may be a lost commit
 * acknowledgement — the row is in the database, the caller does not know it. The repeats of `TseVorgangSigner`
 * whose block would write a second row (the STARTED insert, the SIMULATION quick-sign insert) or a second explanation
 * (the supersede) look for their own committed row first. Each case commits the write, loses its acknowledgement,
 * and asserts the repeat found the row instead of writing it again. (`TseSetupTerminal`'s writes only set or clear
 * terminal flags, so a repeat is idempotent and has no check-first branch to pin.)
 */
@Tag("testdb")
@DisplayName("TSE row writes — a repeat after a lost commit acknowledgement finds its own row")
class TseRowWritesLostAckTest {
    private lateinit var db: TestDbScope

    private lateinit var device: ScriptedTseSignProvider
    private lateinit var lostAck: LostAckTransactor
    private val audit by lazy { db.fiscal.auditService(Json) }

    private val receipt =
        TseSignRequest(
            referenceId = "81",
            entityType = TseEntityType.BILL,
            processType = "Kassenbeleg-V1",
            processData = "Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar",
            clientId = "TER-008",
        )

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        device = ScriptedTseSignProvider()
        lostAck = LostAckTransactor(db.engine.transactor)
        TseDeviceInfoCache.forgetSerialForTests()
    }

    @AfterEach
    fun teardown() = db.close()

    /** The real repository; its inserts and/or superseding marks arm [lostAck] for the transaction they run in. */
    private inner class LosingAckRepository(
        private val loseOnInsert: Boolean = false,
        private val loseOnSupersede: Boolean = false,
        private val delegate: TseTransactionRepository = TseTransactionRepositoryImpl(db.engine),
    ) : TseTransactionRepository by delegate {
        var inserts = 0
            private set
        var supersedes = 0
            private set

        override fun insert(new: NewTseTransaction): TseTransactionRecord {
            inserts++
            if (loseOnInsert && inserts == 1) lostAck.loseNextAck()
            return delegate.insert(new)
        }

        override fun markSuperseded(id: Long): Boolean {
            supersedes++
            if (loseOnSupersede && supersedes == 1) lostAck.loseNextAck()
            return delegate.markSuperseded(id)
        }
    }

    private fun signer(repository: TseTransactionRepository) = db.fiscal.vorgangSigner(device, repository, audit, tx = lostAck)

    private fun rows(): List<TseTransactionRecord> = db.tseTransactions()

    private fun explanationCount(): Int = db.count("tse_explanation").toInt()

    @Test
    fun `a STARTED insert whose acknowledgement is lost is found on the repeat, not inserted twice`() {
        val repository = LosingAckRepository(loseOnInsert = true)

        val signed = runBlocking { signer(repository).sign(receipt) }

        assertEquals(1, lostAck.lostAcks, "the STARTED insert committed and its acknowledgement was lost")
        assertEquals(1, repository.inserts, "the repeat found the committed row instead of inserting again")
        assertEquals(listOf("start", "finish:100:Kassenbeleg-V1"), device.calls, "the device is asked once")
        val row = rows().single()
        assertEquals(signed.id, row.id)
        assertEquals(100L, row.transactionNumber)
        assertEquals(TseTransactionState.FINISHED, row.state)
        assertEquals(receipt.processData, row.processDataHash)
        assertNotNull(row.signature)
    }

    @Test
    fun `a SIMULATION quick-sign whose acknowledgement is lost is found on the repeat, not inserted twice`() {
        device.mode = "SIMULATION"
        val repository = LosingAckRepository(loseOnInsert = true)

        val signed = runBlocking { signer(repository).sign(receipt) }

        assertEquals(1, lostAck.lostAcks, "the quick-sign row committed and its acknowledgement was lost")
        assertEquals(1, repository.inserts, "the repeat found the committed row instead of inserting again")
        assertEquals(listOf("quickSign"), device.calls)
        val row = rows().single()
        assertEquals(signed.id, row.id)
        assertEquals(TseMode.SIMULATION, row.tseMode)
        assertEquals(TseTransactionState.FINISHED, row.state)
        assertEquals(receipt.processData, row.processDataHash)
        assertNotNull(row.signature)
    }

    @Test
    fun `a supersede whose acknowledgement is lost is not explained twice`() {
        // The device closes TANR 100 but its reply is lost: the row stays STARTED.
        device.loseNextFinishReply = true
        val first = assertFailsWith<PosException> { runBlocking { signer(TseTransactionRepositoryImpl(db.engine)).sign(receipt) } }
        assertEquals(PosErrorCode.TSE_COMMUNICATION_TIMEOUT, first.code)
        val repository = LosingAckRepository(loseOnSupersede = true)

        // The retry finds TANR 100 not open, supersedes it (the acknowledgement of that commit is lost) and signs anew.
        val replacement = runBlocking { signer(repository).sign(receipt) }

        assertEquals(1, lostAck.lostAcks, "the supersede committed and its acknowledgement was lost")
        assertEquals(1, repository.supersedes, "the repeat found the row SUPERSEDED and did not mark it again")
        assertEquals(1, explanationCount(), "exactly one SUPERSEDED explanation for TANR 100")
        val (old, new) = rows().also { assertEquals(2, it.size) }
        assertEquals(100L, old.transactionNumber)
        assertEquals(TseTransactionState.SUPERSEDED, old.state)
        assertEquals(new.id, old.supersededById)
        assertEquals(replacement.id, new.id)
        assertEquals(101L, new.transactionNumber)
        assertEquals(TseTransactionState.FINISHED, new.state)
    }
}
