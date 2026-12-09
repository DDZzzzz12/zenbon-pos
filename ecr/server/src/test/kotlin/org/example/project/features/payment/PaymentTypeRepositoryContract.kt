package org.example.project.features.payment

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.payment.data.repository.PaymentTypeRepositoryImpl
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [PaymentTypeRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class PaymentTypeRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: PaymentTypeRepository

    /** The repository's clock; tests move it to tell writes apart. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = PaymentTypeRepositoryImpl(engine) { clock }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(
        hour: Int,
        minute: Int = 0,
        nanos: Int = 0,
    ) {
        clock = LocalDateTime(2030, 1, 1, hour, minute, 0, nanos)
    }

    private fun add(
        name: String,
        active: Boolean = true,
    ): PaymentTypeRecord = write { repository.createPaymentType(name = name, isActive = active) }

    @Test
    fun `create round-trips every field through getPaymentTypeById`() {
        at(11, 30, 123_456_000)
        val created =
            write {
                repository.createPaymentType(
                    name = "BAR",
                    en = "Cash",
                    ch = "现金",
                    isCash = true,
                    isActive = true,
                    createsReceivable = true,
                )
            }
        val read = assertNotNull(write { repository.getPaymentTypeById(created.id) })
        assertEquals(created, read)
        assertEquals("BAR", read.name)
        assertEquals("Cash", read.enName)
        assertEquals("现金", read.chName)
        assertTrue(read.isCash)
        assertFalse(read.isVoucher)
        assertTrue(read.createsReceivable)
        assertTrue(read.isActive)
        assertEquals(LocalDateTime(2030, 1, 1, 11, 30, 0, 123_456_000), read.updatedAt)
    }

    @Test
    fun `create with defaults leaves optional names null and flags false`() {
        val created = add("KARTE")
        assertNull(created.enName)
        assertNull(created.chName)
        assertFalse(created.isCash)
        assertFalse(created.createsReceivable)
    }

    @Test
    fun `findByName matches the exact name, active or not`() {
        val bar = add("BAR")
        val dormant = add("GUTSCHEIN", active = false)
        add("KARTE")

        assertEquals(bar, write { repository.findByName("BAR") })
        assertEquals(dormant, write { repository.findByName("GUTSCHEIN") })
        assertNull(write { repository.findByName("bar") })
        assertNull(write { repository.findByName("BA") })
    }

    @Test
    fun `create and update write is_voucher`() {
        val voucher = write { repository.createPaymentType(name = "GUTSCHEIN", isActive = false, isVoucher = true) }
        assertTrue(voucher.isVoucher)
        assertTrue(assertNotNull(write { repository.findByName("GUTSCHEIN") }).isVoucher)

        val plain = add("BAR")
        assertFalse(plain.isVoucher)
        assertTrue(assertNotNull(write { repository.updatePaymentType(plain.id, isVoucher = true) }).isVoucher)
        // A null isVoucher keeps the stored flag.
        assertTrue(assertNotNull(write { repository.updatePaymentType(plain.id, isActive = false) }).isVoucher)
        assertFalse(assertNotNull(write { repository.updatePaymentType(plain.id, isVoucher = false) }).isVoucher)
    }

    @Test
    fun `an unknown id reads as null`() {
        assertNull(write { repository.getPaymentTypeById(9_999) })
    }

    @Test
    fun `lists exclude inactive unless asked and order by name`() {
        add("UEBERWEISUNG")
        add("KARTE")
        add("BAR")
        add("GUTSCHEIN", active = false)

        assertEquals(listOf("BAR", "KARTE", "UEBERWEISUNG"), write { repository.getAllPaymentTypes() }.map { it.name })
        assertEquals(
            listOf("BAR", "GUTSCHEIN", "KARTE", "UEBERWEISUNG"),
            write { repository.getAllPaymentTypes(includeInactive = true) }.map { it.name },
        )
        assertEquals(listOf("BAR", "KARTE", "UEBERWEISUNG"), write { repository.getActivePaymentTypes() }.map { it.name })
    }

    @Test
    fun `update with only isActive keeps the names and advances updated_at`() {
        at(10)
        val created = write { repository.createPaymentType(name = "BAR", en = "Cash", ch = "现金", isActive = true) }
        at(12)
        val updated = assertNotNull(write { repository.updatePaymentType(created.id, isActive = false) })
        assertFalse(updated.isActive)
        assertEquals("BAR", updated.name)
        assertEquals("Cash", updated.enName)
        assertEquals("现金", updated.chName)
        assertEquals(LocalDateTime(2030, 1, 1, 12, 0, 0, 0), updated.updatedAt)
    }

    @Test
    fun `update changes every field it is given`() {
        val created = add("BAR")
        val updated =
            assertNotNull(
                write {
                    repository.updatePaymentType(
                        created.id,
                        name = "KASSE",
                        en = "Till",
                        ch = "收银",
                        isCash = true,
                        isActive = false,
                        createsReceivable = true,
                    )
                },
            )
        assertEquals("KASSE", updated.name)
        assertEquals("Till", updated.enName)
        assertEquals("收银", updated.chName)
        assertTrue(updated.isCash)
        assertFalse(updated.isActive)
        assertTrue(updated.createsReceivable)
    }

    @Test
    fun `update of an unknown id returns null`() {
        assertNull(write { repository.updatePaymentType(9_999, isActive = false) })
    }

    @Test
    fun `delete deactivates and leaves updated_at`() {
        at(10)
        val created = add("BAR")
        at(14)
        assertTrue(write { repository.deletePaymentType(created.id) })
        val read = assertNotNull(write { repository.getPaymentTypeById(created.id) })
        assertFalse(read.isActive)
        assertEquals(created.updatedAt, read.updatedAt)
    }

    @Test
    fun `delete of an unknown id returns false`() {
        assertFalse(write { repository.deletePaymentType(9_999) })
    }

    @Test
    fun `existsByName with and without excludeId`() {
        val bar = add("BAR")
        assertTrue(write { repository.existsByName("BAR") })
        assertFalse(write { repository.existsByName("BAR", excludeId = bar.id) })
        assertTrue(write { repository.existsByName("BAR", excludeId = bar.id + 1) })
        assertFalse(write { repository.existsByName("KARTE") })
    }

    @Test
    fun `counts total and active`() {
        add("BAR")
        add("KARTE")
        add("GUTSCHEIN", active = false)
        assertEquals(3, write { repository.countPaymentTypes() })
        assertEquals(2, write { repository.countPaymentTypes(activeOnly = true) })
    }

    @Test
    fun `getPaymentTypesUpdatedAfter is strict, active only and ordered by updated_at then id`() {
        at(9)
        add("OLD")
        at(10)
        val first = add("FIRST")
        val second = add("SECOND")
        at(11)
        add("INACTIVE", active = false)
        at(12)
        val last = add("LAST")

        fun after(hour: Int) = write { repository.getPaymentTypesUpdatedAfter(LocalDateTime(2030, 1, 1, hour, 0, 0, 0)) }.map { it.id }

        assertEquals(listOf(last.id), after(11))
        // FIRST and SECOND carry exactly 10:00, so a `since` of 10:00 excludes both.
        assertEquals(listOf(last.id), after(10))
        // Rows sharing a stamp are ordered by id; the inactive row never appears.
        assertEquals(listOf(first.id, second.id, last.id), after(9))
    }

    @Test
    fun `getPaymentTypesUpdatedAfter excludes a row stamped exactly at since, also when since has nanoseconds`() {
        at(10, 0, 123_456_000)
        val stamped = add("STAMPED")
        assertEquals(emptyList(), write { repository.getPaymentTypesUpdatedAfter(stamped.updatedAt) })
        // 123_456_789 ns truncates to the stored 123_456 us, so the row is still not "after" it.
        assertEquals(
            emptyList(),
            write { repository.getPaymentTypesUpdatedAfter(LocalDateTime(2030, 1, 1, 10, 0, 0, 123_456_789)) },
        )
        assertEquals(
            listOf(stamped.id),
            write { repository.getPaymentTypesUpdatedAfter(LocalDateTime(2030, 1, 1, 10, 0, 0, 123_455_000)) }.map { it.id },
        )
    }

    @Test
    fun `a duplicate name is a unique violation`() {
        add("BAR")
        val failure = assertFailsWith<Throwable> { add("BAR") }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `deleteAll empties the table`() {
        add("BAR")
        add("KARTE")
        write { repository.deleteAll() }
        assertEquals(0, write { repository.countPaymentTypes() })
    }
}
