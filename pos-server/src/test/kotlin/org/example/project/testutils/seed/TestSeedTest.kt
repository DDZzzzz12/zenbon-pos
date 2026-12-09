package org.example.project.testutils.seed

import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.testutils.SqliteTestDbHandle
import org.example.project.testutils.TestDb
import org.example.project.testutils.TestDbHandle
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** [BootDefaults], [TestSeed], [TestRowWriter] and [TestSql] on a `TestDb` database, with no Exposed and no Koin of the app. */
@Tag("testdb")
@DisplayName("The step-5 seeding helpers write through the repositories onto TestDb")
class TestSeedTest {
    private lateinit var db: TestDbHandle
    private lateinit var seed: TestSeed
    private lateinit var sql: TestSql

    @BeforeEach
    fun setUp() {
        db = TestDb.newDatabase()
        seed = TestSeed(db.engine)
        sql = TestSql(db.dataSource)
    }

    @AfterEach
    fun tearDown() {
        seed.close()
        db.close()
    }

    @Test
    fun `the boot defaults are what a booted fresh install holds`() {
        BootDefaults.seed(db.engine)

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), sql.longs("SELECT id FROM location_types ORDER BY id"))
        assertEquals(listOf(4L, 5L), sql.longs("SELECT id FROM location_types WHERE is_system ORDER BY id"))
        assertEquals(
            EmployeeRole.TERMINAL_DEVICE.name,
            sql.string(
                "SELECT g.code FROM employees e JOIN employee_permission_group eg ON eg.employee_id = e.employee_id " +
                    "JOIN permission_group g ON g.id = eg.group_id WHERE e.username = ?",
                TerminalEmployee.USERNAME,
            ),
        )
        BootDefaults.seed(db.engine)
        assertEquals(5L, sql.long("SELECT count(*) FROM location_types"), "the boot defaults are idempotent, as boot is")
    }

    @Test
    fun `fixtures land in the TestDb database with the TestData defaults`() {
        BootDefaults.seed(db.engine)
        val shop = seed.shop(ustIdNr = "DE123456789")
        val admin = seed.admin()
        val vat = seed.defaultVatRates().first()
        val product = seed.product(seed.category("C").id, price = "20.0000")
        val session = seed.tableWithSession("T9", owner = admin.id)
        val line = seed.orderItem(session.sessionId, product.id, "20.00", vat, ItemStatus.CANCELLED)

        assertEquals(listOf("12345/67890|DE123456789"), sql.strings("SELECT shop_tax_number || '|' || ust_id_nr FROM shop_info WHERE shop_id = ?", shop.shopId))
        assertEquals("ADMIN", seed.employeeByUsername("admin").let { sql.string("SELECT role FROM employees WHERE employee_id = ?", it.id) })
        assertEquals(
            "OCCUPIED|${session.sessionId}",
            sql.string("SELECT table_status || '|' || current_table_session_id FROM r_table WHERE table_id = ?", session.tableId),
        )
        assertEquals("CANCELLED", sql.string("SELECT item_status FROM t_order_item WHERE id = ?", line))

        seed.completeAndFree(session)
        assertEquals("FREE", sql.string("SELECT table_status FROM r_table WHERE table_id = ?", session.tableId))
    }

    @Test
    fun `the row builder writes what no repository can and refuses what it cannot bind`() {
        val id =
            seed.rows.insert(
                "terminals",
                "device_id" to "dev-1",
                "terminal_id" to "TILL-1",
                "fiscal" to true,
                "registered_at" to kotlinx.datetime.LocalDateTime(2026, 3, 2, 8, 0),
                "last_seen_at" to kotlinx.datetime.LocalDateTime(2026, 3, 2, 8, 0),
            )
        assertEquals("TILL-1|2026-03-02 08:00:00", sql.string("SELECT terminal_id || '|' || registered_at FROM terminals WHERE id = ?", id))
        assertEquals(1L, seed.rows.update("terminals", mapOf("is_active" to false), mapOf("id" to id)))
        assertEquals(1L, seed.rows.delete("terminals", mapOf("terminal_id" to "TILL-1")))
        assertFailsWith<IllegalArgumentException> { seed.rows.insert("terminals", "device_id" to Any()) }
        assertFailsWith<IllegalArgumentException> { seed.rows.delete("terminals; DROP TABLE x", mapOf("id" to 1L)) }
    }

    @Test
    fun `on SQLite the row builder writes timestamps and booleans the way the column adapters read them`() {
        val sqlite = SqliteTestDbHandle.open()
        val rows = TestSeed(sqlite.engine).rows
        val reads = TestSql(sqlite.dataSource)
        try {
            val at = kotlinx.datetime.LocalDateTime(2026, 3, 2, 8, 0)
            val id =
                rows.insert(
                    "terminals",
                    "device_id" to "dev-1",
                    "terminal_id" to "TILL-1",
                    "fiscal" to true,
                    "registered_at" to at,
                    "last_seen_at" to at,
                )
            assertEquals(LocalDateTimeTextAdapter.encode(at), reads.string("SELECT registered_at FROM terminals WHERE id = ?", id))
            assertEquals(LocalDateTimeTextAdapter.decode(reads.string("SELECT last_seen_at FROM terminals WHERE id = ?", id)!!), at)
            assertEquals(1L, rows.update("terminals", mapOf("is_active" to false), mapOf("id" to id)))
            assertEquals(1L, reads.long("SELECT count(*) FROM terminals WHERE id = ? AND is_active = ?", id, false))
        } finally {
            sqlite.close()
        }
    }
}
