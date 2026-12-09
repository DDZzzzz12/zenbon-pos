package org.example.project.repository

import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.tseTransactionRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.test.assertFailsWith

/**
 * Guards the per-device uniqueness of `tse_transaction` (composite index
 * `tse_transaction_serial_number_unique`, mirrored by Flyway V85).
 *
 * Regression: the original schema had a GLOBAL unique on `transaction_number`, which
 * rejected valid receipts from a new/replacement TSE whose counter restarts at 1 and
 * collides with numbers left by the previous device:
 *   duplicate key value violates unique constraint "tse_transaction_transaction_number_unique"
 *   Key (transaction_number)=(3) already exists.
 *
 * Runs on TestDb (step 5 S4j): the fresh-install Postgres baseline, so the composite index under test is the one a
 * fresh install gets (the H2 version checked the Exposed-created schema). The duplicate surfaces as the driver's
 * `SQLException` (it was an `ExposedSQLException`, which wraps one).
 */
@Tag("testdb")
class TseTransactionUniqueIndexTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun insertTx(
        serial: String,
        txNumber: Long,
    ) = db.seed.tseTransactionRow(serial = serial, transactionNumber = txNumber, tseMode = TseMode.NORMAL, processType = "Kassenbeleg-V1")

    @Test
    fun `same transaction number is allowed across different TSE serials`() {
        // Old device used numbers 1..3.
        insertTx(serial = "OLD-TSE-SERIAL", txNumber = 1)
        insertTx(serial = "OLD-TSE-SERIAL", txNumber = 2)
        insertTx(serial = "OLD-TSE-SERIAL", txNumber = 3)

        // New device restarts at 1 — previously this collided on the global unique.
        insertTx(serial = "NEW-TSE-SERIAL", txNumber = 1)
        insertTx(serial = "NEW-TSE-SERIAL", txNumber = 2)
        insertTx(serial = "NEW-TSE-SERIAL", txNumber = 3)

        assertEquals(6L, db.sql.long("SELECT count(*) FROM tse_transaction"))
    }

    @Test
    fun `duplicate transaction number within the same TSE serial is rejected`() {
        insertTx(serial = "TSE-A", txNumber = 7)
        assertFailsWith<SQLException> {
            insertTx(serial = "TSE-A", txNumber = 7)
        }
    }
}
