package org.example.project.testutils

import org.example.project.db.EngineKind
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TestEnginesTest {
    @Test
    fun `an unset or blank property means Postgres`() {
        assertEquals(EngineKind.POSTGRES, TestEngines.parse(null))
        assertEquals(EngineKind.POSTGRES, TestEngines.parse(""))
        assertEquals(EngineKind.POSTGRES, TestEngines.parse("postgres"))
    }

    @Test
    fun `sqlite is recognised case-insensitively`() {
        assertEquals(EngineKind.SQLITE, TestEngines.parse("SQLite"))
    }

    @Test
    fun `an unknown value is refused`() {
        assertFailsWith<IllegalArgumentException> { TestEngines.parse("h2") }
    }

    @Test
    fun `the current engine is parsed from the property`() {
        assertEquals(TestEngines.parse(System.getProperty(TestEngines.PROPERTY)), TestEngines.current)
    }
}
