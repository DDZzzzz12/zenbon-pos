package org.example.project.features.finance

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import org.example.project.features.finance.data.service.BookkeepingStartServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The default is written on first use, not declared in the enum: a date baked into
 * `ConfigKey.defaultValue` is already stale when the release ships.
 *
 * Two properties matter here and they used to be one. **Any** entry point creates the value —
 * including `cutoff()`, which the invoice list calls — because filtering correctness must not depend
 * on which screen the operator opened first. And the banner is driven by a **stored**
 * acknowledgement rather than by a one-shot flag on whichever response happened to do the write:
 * `get()` is therefore idempotent, and the banner survives a reload.
 */
@Tag("testdb")
@DisplayName("Buchungsbeginn setting")
class BookkeepingStartServiceTest {
    private lateinit var db: TestDbScope

    private val service by lazy { BookkeepingStartServiceImpl(db.seed.repository(), db.seed.repository(), db.seed.repository()) }

    @BeforeEach
    fun open() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun close() {
        db.close()
    }

    private fun setup() {
        db.seed.shop()
        db.seed.manager()
    }

    /** The old tests ran inside `testApp`; the service needs only its repositories, so [block] runs on the scope. */
    private fun withService(
        setupData: () -> Unit = {},
        block: () -> Unit,
    ) {
        setupData()
        block()
    }

    @Test
    fun `the first read writes the first day of the current month`() {
        withService(setupData = { setup() }) {
            val first = runBlocking { service.get() }

            assertTrue(first.needsAcknowledgement, "nobody has confirmed the date yet")
            val date = LocalDate.parse(first.startDate)
            assertEquals(1, date.day, "the default is the first of the month")
        }
    }

    /**
     * The hole this replaced: `cutoff()` was a pure read returning null while the setting was
     * missing, and null means "filter nothing". A shop whose operator never opened Zuordnung had no
     * cut-off at all.
     */
    @Test
    fun `the cut-off creates the setting when there is none`() {
        withService(setupData = { setup() }) {
            val cutoff = runBlocking { service.cutoff() }

            assertNotNull(cutoff, "reading the cut-off must establish it, not skip filtering")
            assertEquals(1, cutoff.date.day)
            assertEquals(cutoff.date.toString(), runBlocking { service.get() }.startDate)
        }
    }

    @Test
    fun `the cut-off without a shop writes nothing`() {
        withService {
            assertNull(runBlocking { service.cutoff() }, "no shop, nothing to cut off")
            assertEquals(
                0L,
                db.sql.long("SELECT COUNT(*) FROM shop_configuration"),
                "shop_configuration must stay empty when there is no shop",
            )
        }
    }

    @Test
    fun `reading it twice is idempotent`() {
        withService(setupData = { setup() }) {
            val first = runBlocking { service.get() }
            val second = runBlocking { service.get() }

            assertEquals(first.startDate, second.startDate)
            assertTrue(
                second.needsAcknowledgement,
                "a read must not consume the banner — a reload at the wrong moment would lose it",
            )
        }
    }

    @Test
    fun `acknowledging it is durable`() {
        withService(setupData = { setup() }) {
            runBlocking { service.get() }

            val acknowledged = runBlocking { service.acknowledge() }
            assertFalse(acknowledged.needsAcknowledgement)

            assertFalse(
                runBlocking { service.get() }.needsAcknowledgement,
                "the acknowledgement is stored, so it survives a re-read",
            )
        }
    }

    @Test
    fun `choosing a date acknowledges it too`() {
        withService(setupData = { setup() }) {
            runBlocking { service.get() }

            val updated = runBlocking { service.update("2025-01-01") }
            assertEquals("2025-01-01", updated.startDate)
            assertFalse(updated.needsAcknowledgement)

            val reread = runBlocking { service.get() }
            assertEquals("2025-01-01", reread.startDate)
            assertFalse(reread.needsAcknowledgement, "an operator who picked a date has seen it")
        }
    }

    @Test
    fun `a malformed date is rejected rather than stored`() {
        withService(setupData = { setup() }) {
            runBlocking { service.get() }

            for (bad in listOf("", "  ", "01.09.2026", "2026-13-01", "nicht-ein-datum")) {
                val error =
                    kotlin.runCatching { runBlocking { service.update(bad) } }.exceptionOrNull()
                assertTrue(
                    error != null,
                    "'$bad' must be refused — a bad date here silently empties both work lists",
                )
            }
            assertFalse(runBlocking { service.get() }.startDate.isBlank())
        }
    }
}
