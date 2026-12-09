package org.example.project.testutils

import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("testdb")
class SqliteTestDbHandleTest {
    @Test
    fun `opens an installation schema, writes through a repository, serves JDBC reads and removes its file on close`() {
        val handle = SqliteTestDbHandle.open()
        val sql = TestSql(handle.dataSource)
        val file = sql.rows("PRAGMA database_list").single { it["name"] == "main" }["file"] as String
        try {
            assertTrue(File(file).isFile)
            assertEquals(1L, sql.long("PRAGMA foreign_keys"))
            val seed = TestSeed(handle.engine)
            try {
                val category = seed.category("Getränke")
                assertEquals("Getränke", sql.string("SELECT name FROM product_category WHERE id = ?", category.id))
            } finally {
                seed.close()
            }
        } finally {
            handle.close()
        }
        assertFalse(File(file).exists())
    }
}
