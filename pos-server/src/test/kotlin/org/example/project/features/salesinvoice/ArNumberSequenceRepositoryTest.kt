package org.example.project.features.salesinvoice

import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@Tag("testdb")
class ArNumberSequenceRepositoryTest {
    /** One write transaction on a fresh TestDb database, the repository on its engine. */
    private fun withRepo(block: ArNumberSequenceRepositoryImpl.() -> Unit) =
        TestDbScope.open(bootDefaults = false).use { db -> db.seed.write { ArNumberSequenceRepositoryImpl(db.engine).block() } }

    @Test
    fun `the first number of a year is one, zero-padded`() {
        withRepo {
            assertEquals("RG-2027-00001", nextNumber(prefix = "RG", year = 2027))
        }
    }

    @Test
    fun `numbers increment without gaps`() {
        withRepo {
            val issued = (1..5).map { nextNumber(prefix = "RG", year = 2027) }
            assertEquals(
                listOf("RG-2027-00001", "RG-2027-00002", "RG-2027-00003", "RG-2027-00004", "RG-2027-00005"),
                issued,
            )
        }
    }

    @Test
    fun `each year has its own counter`() {
        withRepo {
            nextNumber(prefix = "RG", year = 2027)
            nextNumber(prefix = "RG", year = 2027)

            assertEquals("RG-2028-00001", nextNumber(prefix = "RG", year = 2028))
            assertEquals("RG-2027-00003", nextNumber(prefix = "RG", year = 2027))
        }
    }

    @Test
    fun `a start value shifts the first number only`() {
        withRepo {
            assertEquals("RG-2027-00144", nextNumber(prefix = "RG", year = 2027, startAt = 144L))
            assertEquals(
                "RG-2027-00145",
                nextNumber(prefix = "RG", year = 2027, startAt = 999L),
                "startAt seeds a new counter; it never resets a running one",
            )
        }
    }

    @Test
    fun `padding is a floor, not a truncation`() {
        withRepo {
            assertEquals(
                "RG-2027-100000",
                nextNumber(prefix = "RG", year = 2027, startAt = 100_000L),
                "a number wider than the padding is printed in full, never cut",
            )
        }
    }
}
