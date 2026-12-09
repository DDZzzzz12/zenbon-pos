package org.example.project.features.zBon

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.error.PosErrorCode
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.zBon.domain.ZBonPeriodOverlapException
import org.example.project.features.zBon.domain.ZBonPeriods
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.closing.fiscalRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * [ZBonPeriods] on the TestDb engine: where the next closing's period starts (the last closing's end, else the first
 * session's day, else the earliest open Kassenbuch entry's day, else base's 400), and the overlap refusal.
 */
@Tag("testdb")
class ZBonPeriodsTest {
    private lateinit var db: TestDbScope
    private lateinit var admin: UUID
    private var shop = 0L

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        admin = db.seed.adminOrNew().id
        shop = db.seed.shop().shopId
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private fun startOf(): LocalDateTime =
        db.seed.read {
            ZBonPeriods.startOf(
                db.seed.repository<ZBonRecordRepository>(),
                db.seed.repository<TableSessionRepository>(),
                db.seed.repository<KassenbuchRecordRepository>(),
            )
        }

    private fun entry(
        createdAt: LocalDateTime,
        locked: Boolean = false,
    ) = db.fiscalRows.kassenbuchHeader(
        shopId = shop,
        cashBookId = db.seed.fiscalBook(shop).id,
        employeeId = admin,
        entryType = KassenbuchEntryType.CASH_DEPOSIT,
        belegNr = "2026-03-${createdAt.day.toString().padStart(4, '0')}",
        belegDatum = "01.03.2026",
        belegtext = "Privateinlage",
        waehrung = "EUR",
        totalAmount = BigDecimal("50.00"),
        currentBalance = BigDecimal("50.00"),
        createdAt = createdAt,
        isLocked = locked,
    )

    private fun zBon(
        start: LocalDateTime,
        end: LocalDateTime,
        nummer: Long,
    ) = db.fiscalRows.zBonOver(shop, admin, start, end, nummer)

    /** Sets session [sessionId]'s start (the H2 test assigned `TableSession.startTime`; no repository backdates one). */
    private fun startSessionAt(
        sessionId: Long,
        at: LocalDateTime,
    ) = db.seed.rows.update("table_session", mapOf("start_time" to at), mapOf("table_session_id" to sessionId))

    @Test
    fun `after a closing the period starts at its end_time`() {
        val firstEnd = LocalDateTime(2026, 3, 1, 22, 15, 30)
        val lastEnd = LocalDateTime(2026, 3, 2, 21, 5, 0)
        zBon(LocalDateTime(2026, 3, 1, 0, 0), firstEnd, nummer = 1)
        zBon(firstEnd, lastEnd, nummer = 2)
        db.seed.tableWithSession("P1")
        entry(LocalDateTime(2026, 1, 1, 8, 0))

        assertEquals(lastEnd, startOf(), "the highest-id closing's end, not a session's or an entry's day")
    }

    @Test
    fun `a first closing starts at the first session's day`() {
        val first = db.seed.tableWithSession("P1").sessionId
        val second = db.seed.tableWithSession("P2").sessionId
        startSessionAt(first, LocalDateTime(2026, 3, 4, 17, 45, 12))
        startSessionAt(second, LocalDateTime(2026, 3, 1, 9, 0))
        entry(LocalDateTime(2026, 2, 1, 8, 0))

        assertEquals(LocalDateTime(2026, 3, 4, 0, 0, 0), startOf(), "the lowest-id session, at midnight, before any entry")
    }

    @Test
    fun `with no session, at the earliest unlocked entry's day`() {
        entry(LocalDateTime(2026, 3, 6, 10, 0))
        entry(LocalDateTime(2026, 3, 5, 23, 59, 59))
        entry(LocalDateTime(2026, 2, 1, 8, 0), locked = true)

        assertEquals(LocalDateTime(2026, 3, 5, 0, 0, 0), startOf())
    }

    @Test
    fun `with neither, base's 400 text`() {
        entry(LocalDateTime(2026, 2, 1, 8, 0), locked = true)

        val refusal = assertFailsWith<PosException> { startOf() }

        assertEquals(PosErrorCode.VALIDATION_FAILED, refusal.code)
        assertEquals(HttpStatusCode.BadRequest, refusal.httpStatus)
        assertEquals(
            "Cannot determine the closing period: the shop has no session and no open Kassenbuch entry to start it from",
            refusal.message,
        )
    }

    @Test
    fun `a stored closing of the shop ending after the start is base's overlap refusal`() {
        val end = LocalDateTime(2026, 3, 2, 21, 5, 0)
        zBon(LocalDateTime(2026, 3, 1, 0, 0), end, nummer = 7)
        val other = db.seed.shop(shopName = "Other").shopId
        val zBons = db.seed.repository<ZBonRecordRepository>()

        db.seed.read { ZBonPeriods.requireNoOverlap(zBons, shop, end) }
        db.seed.read { ZBonPeriods.requireNoOverlap(zBons, other, LocalDateTime(2026, 3, 1, 0, 0)) }
        val refusal =
            assertFailsWith<ZBonPeriodOverlapException> {
                db.seed.read { ZBonPeriods.requireNoOverlap(zBons, shop, LocalDateTime(2026, 3, 2, 21, 4, 59)) }
            }
        assertEquals(
            "Z-report already exists for overlapping period: Z-Bon 7 ends at 2026-03-02T21:05, after the new period " +
                "start 2026-03-02T21:04:59",
            refusal.message,
        )
    }
}
