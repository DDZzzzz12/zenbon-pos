package org.example.project.testutils.seed

import org.example.project.db.DatabaseEngine
import org.example.project.testutils.TestDb
import org.example.project.testutils.TestDbHandle
import org.example.project.utils.log.AuditBridge

/**
 * One test's own [TestDb] database with its boot data and fixtures, for the host tests that drive the fiscal services
 * by hand (step 5, S4b): a fresh copy of the fresh-install template, [BootDefaults] seeded first (so seeded ids come
 * out as on a booted install), the engine installed into [AuditBridge] (the static audit helpers write through it),
 * and the three fixture views on the same engine — [seed] (the production repositories), [fiscal] (the hand-shaped
 * fiscal rows) and [sql] (plain JDBC reads).
 *
 * ```
 * private lateinit var db: FiscalTestDb
 * @BeforeEach fun setUp() { db = FiscalTestDb.open() }
 * @AfterEach fun tearDown() = db.close()
 * ```
 *
 * [close] closes the fixtures and drops the database.
 */
class FiscalTestDb private constructor(
    val handle: TestDbHandle,
) : AutoCloseable {
    val engine: DatabaseEngine get() = handle.engine
    val seed: TestSeed = TestSeed(handle.engine)
    val fiscal: FiscalRows = FiscalRows(seed.rows)
    val sql: TestSql = TestSql(handle.dataSource)

    override fun close() {
        try {
            seed.close()
        } finally {
            handle.close()
        }
    }

    companion object {
        fun open(): FiscalTestDb {
            val handle = TestDb.newDatabase()
            try {
                BootDefaults.seed(handle.engine)
                AuditBridge.install(handle.engine)
            } catch (e: Exception) {
                handle.close()
                throw e
            }
            return FiscalTestDb(handle)
        }
    }
}
