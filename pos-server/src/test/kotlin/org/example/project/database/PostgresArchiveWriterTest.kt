package org.example.project.database

import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import org.example.project.db.archive.CsvReader
import org.example.project.db.archive.TableManifest
import org.example.project.features.backup.data.service.PostgresBackupEngine
import org.example.project.testutils.PostgresBoot
import org.example.project.testutils.PostgresTestDatabase
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Postgres archive writer: canonical spelling whatever the session time zone, primary-key order in byte collation, an exact manifest. */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresArchiveWriterTest {
    private lateinit var pg: PostgresTestDatabase
    private lateinit var archive: InMemoryArchive

    @BeforeAll
    fun writeOnce() {
        pg = PostgresTestDatabase.start()
        PostgresBoot.setup(pg.freshDatabaseConfig())
        val ds = DatabaseFactory.getDataSource() as HikariDataSource
        ds.connection.use { conn ->
            // The pool hands out autoCommit=false connections (application.yaml); commit each seed statement.
            conn.autoCommit = true
            conn.createStatement().use { st ->
                st.execute("ALTER DATABASE \"${conn.catalog}\" SET timezone TO 'Europe/Berlin'")
                st.execute(
                    "INSERT INTO shop_info (shop_id, shop_name, shop_address, shop_city, zip_code, shop_country, shop_phone, create_at) " +
                        "VALUES (1, 'Café', 'Str 1', 'Köln', 50667, 'DE', '', '2026-03-14 09:00:00') ON CONFLICT DO NOTHING",
                )
                st.execute(
                    "INSERT INTO product_category (id, name, en_name, description, is_active, sort_position, updated_at, visibility) VALUES " +
                        "(901, 'a,b', '', ' lead ', false, 2.5, '2026-03-14 10:00:00.5', 'EVERYWHERE'), " +
                        "(902, 'Getränke 汉字', NULL, E'l1\\nl2', true, 1, '2026-03-14 10:00:00', 'EVERYWHERE')",
                )
                st.execute("DELETE FROM update_settings")
                st.execute(
                    "INSERT INTO update_settings (id, channel, api_base_url, auto_apply, last_checked_at, updated_at) " +
                        "VALUES (1, 'PUBLIC', 'https://api.github.com', true, '2026-03-14 09:00:00.5+01', '2026-03-14 08:00:00+00')",
                )
                st.execute(
                    "INSERT INTO room_element (element_id, element_type, height, location_type_id, position_x, position_y, rotation, width, " +
                        "created_at, updated_at) " +
                        "VALUES (901, 'WALL', 100, 1, 1.5, 0.000015, 0, 12.3, '2026-03-14 09:00:00', '2026-03-14 09:00:00')",
                )
                listOf("zz_b", "zz_B", "zz_a").forEach { key ->
                    st.execute("INSERT INTO shop_configuration (shop_id, key, value) VALUES (1, '$key', '{\"a\": 1}')")
                }
            }
        }
        // New connections only: the pool's open ones still have the old zone.
        ds.hikariPoolMXBean.softEvictConnections()
        archive = InMemoryArchive()
        archive.manifest = runBlocking { PostgresBackupEngine(LiveDataSourceProvider { ds }).write(archive) }
    }

    @AfterAll
    fun stop() {
        PostgresBoot.teardown()
        pg.close()
    }

    private fun rows(table: String): List<List<String?>> = CsvReader(archive.csv.getValue(table).iterator()).asSequence().toList()

    private fun row(
        table: String,
        column: String,
        value: String,
    ): Map<String, String?> {
        val all = rows(table)
        val header = all.first().map { it!! }
        return all.drop(1).map { header.zip(it).toMap() }.single { it[column] == value }
    }

    @Test
    fun `timestamps, booleans, decimals and reals are written canonically`() {
        val cat = row("product_category", "id", "901")
        assertEquals("a,b", cat["name"])
        assertEquals("", cat["en_name"])
        assertEquals(" lead ", cat["description"])
        assertEquals("false", cat["is_active"])
        assertEquals("2.50000", cat["sort_position"])
        assertEquals("2026-03-14T10:00:00.500000", cat["updated_at"])
        assertEquals("l1\nl2", row("product_category", "id", "902")["description"])
        assertEquals(null, row("product_category", "id", "902")["en_name"])

        val upd = row("update_settings", "id", "1")
        assertEquals("true", upd["auto_apply"])
        assertEquals("2026-03-14T08:00:00.500000Z", upd["last_checked_at"])
        assertEquals("2026-03-14T08:00:00.000000Z", upd["updated_at"])

        val el = row("room_element", "element_id", "901")
        assertEquals("100", el["height"])
        assertEquals("1.5", el["position_x"])
        assertEquals("0.000015", el["position_y"])
        assertEquals("0", el["rotation"])
        assertEquals("12.3", el["width"])
    }

    @Test
    fun `rows come out in primary-key order with binary collation`() {
        val keys = rows("shop_configuration").drop(1).map { it[rows("shop_configuration").first().indexOf("key")] }.filter { it!!.startsWith("zz_") }
        assertEquals(listOf("zz_B", "zz_a", "zz_b"), keys)
    }

    @Test
    fun `the manifest counts and totals what was written`() {
        val manifest = archive.manifest!!
        assertEquals("POSTGRES", manifest.engine)
        val cat = manifest.tables.getValue("product_category")
        assertEquals(rows("product_category").size - 1L, cat.rows)
        assertTrue(cat.totals.keys == setOf("sort_position"), cat.totals.toString())
        assertEquals(archive.csv.keys, manifest.tables.keys)
        assertEquals(TableManifest(1, emptyMap()), manifest.tables.getValue("update_settings"))
    }
}
