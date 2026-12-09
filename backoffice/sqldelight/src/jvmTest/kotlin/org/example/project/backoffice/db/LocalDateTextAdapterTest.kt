package org.example.project.backoffice.db

import kotlinx.datetime.LocalDate
import org.example.project.db.testing.EmbeddedPostgresServer
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalDateTextAdapterTest {
    @Test
    fun encodeIsIsoAndFixedWidth() {
        assertEquals("2026-11-05", LocalDateTextAdapter.encode(LocalDate(2026, 11, 5)))
        assertEquals("0999-01-02", LocalDateTextAdapter.encode(LocalDate(999, 1, 2)))
    }

    @Test
    fun roundTrips() {
        val date = LocalDate(2024, 2, 29)
        assertEquals(date, LocalDateTextAdapter.decode(LocalDateTextAdapter.encode(date)))
    }

    @Test
    fun decodesWhatPostgresReturnsForADateColumn() {
        val text =
            EmbeddedPostgresServer.newDatabase().connection.use { conn ->
                conn.createStatement().use { st ->
                    st.execute("CREATE TABLE d (\"date\" DATE NOT NULL)")
                    st.execute("INSERT INTO d VALUES (DATE '2026-11-05')")
                    st.executeQuery("SELECT \"date\" FROM d").use { rs ->
                        rs.next()
                        rs.getString(1)
                    }
                }
            }
        assertEquals(LocalDate(2026, 11, 5), LocalDateTextAdapter.decode(text))
    }
}
