package org.example.project.features.tse

import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.tseTransactionRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The signer's repository lookups: current-by-reference (never SUPERSEDED, newest first),
 * legacy-signed fallback (entity_type NULL, matched by exact process data), and the two
 * supersede-bookkeeping writes. On TestDb; the rows are written by the row builder.
 */
@Tag("testdb")
class TseTransactionRepositoryLookupTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { TseTransactionRepositoryImpl(db.engine) }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() = db.close()

    private fun newTransaction(
        transactionNumber: Long,
        referenceId: String?,
        entityType: String?,
        processDataHash: String? = "process-data",
        signature: String? = "sig",
        state: TseTransactionState = TseTransactionState.FINISHED,
        processType: String = "Kassenbeleg-V1",
    ): Long =
        db.seed.tseTransactionRow(
            serial = "SIM-1",
            transactionNumber = transactionNumber,
            processType = processType,
            tseMode = TseMode.SIMULATION,
            referenceId = referenceId,
            entityType = entityType,
            processDataHash = processDataHash,
            signature = signature,
            state = state.name,
        )

    @Test
    fun `findCurrentByReference skips a SUPERSEDED row even when it is the newest`() {
        db.seed.write {
            // The FINISHED row is created FIRST (lower id); the SUPERSEDED row is created LAST
            // (highest id), so a plain "newest by id" lookup with no state filter would wrongly
            // return it. The filter must reject it and fall back to the older FINISHED row.
            newTransaction(1L, "5179", "BILL")
            newTransaction(2L, "5179", "BILL", state = TseTransactionState.SUPERSEDED)
        }

        val result = db.seed.write { repo.findCurrentByReference("5179", "BILL") }

        assertEquals(1L, result?.transactionNumber)
    }

    @Test
    fun `findCurrentByReference does not match a different entity type`() {
        db.seed.write { newTransaction(1L, "5179", "BILL") }

        val result = db.seed.write { repo.findCurrentByReference("5179", "ORDER") }

        assertNull(result)
    }

    @Test
    fun `findLegacySigned finds a signed row with null entity_type and exact process data`() {
        db.seed.write { newTransaction(1L, "5179", null, processDataHash = "exact-payload") }

        val found = db.seed.write { repo.findLegacySigned("5179", "Kassenbeleg-V1", "exact-payload") }
        assertEquals(1L, found?.transactionNumber)

        val notFound = db.seed.write { repo.findLegacySigned("5179", "Kassenbeleg-V1", "different-payload") }
        assertNull(notFound)
    }

    @Test
    fun `findLegacySigned does not adopt a row signed for a different process type`() {
        db.seed.write { newTransaction(1L, "5179", null, processDataHash = "exact-payload", processType = "Bestellung-V1") }

        assertNull(
            db.seed.write { repo.findLegacySigned("5179", "Kassenbeleg-V1", "exact-payload") },
            "one reference id can carry Vorgänge of different kinds; the payload alone must not adopt across them",
        )
    }

    @Test
    fun `findLegacySigned adopts the OLDEST matching row, deterministically`() {
        db.seed.write {
            newTransaction(7L, "5179", null, processDataHash = "exact-payload")
            newTransaction(8L, "5179", null, processDataHash = "exact-payload")
        }

        repeat(2) {
            assertEquals(
                7L,
                db.seed.write { repo.findLegacySigned("5179", "Kassenbeleg-V1", "exact-payload") }?.transactionNumber,
                "an unordered firstOrNull() could hand back either row and change its mind between calls",
            )
        }
    }

    @Test
    fun `markSuperseded sets state and linkReplacement sets supersededById`() {
        // The signer's own order: the original is superseded before its replacement is written, as the one-live-row
        // unique index (fresh baseline, V142) requires; H2 had no such index and wrote both rows first.
        val originalId = newTransaction(1L, "5179", "BILL")
        db.seed.write { repo.markSuperseded(originalId) }
        val replacementId = newTransaction(2L, "5179", "BILL")
        db.seed.write { repo.linkReplacement(originalId, replacementId) }

        val original = db.seed.read { repo.findById(originalId) }!!
        assertEquals(TseTransactionState.SUPERSEDED, original.state)
        assertEquals(replacementId, original.supersededById)
    }
}
