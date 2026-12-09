package org.example.project.features.zBon

import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.zBon.data.service.ClosingTableRelease
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closingTableRelease
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.inTransactionStrings
import org.example.project.testutils.seed.zbon.rolledBack
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [ClosingTableRelease.release] (records, SQL writes, row locks in id order). Each case seeds one day's tables and
 * sessions and runs the release on it in a rolled-back transaction: the refusal, or the cards (`timestamp` aside) and
 * every `r_table`/`table_session` row afterwards, are pinned outright. The Z10 cases of
 * `ZBonClosingFailureCharacterisationTest` (open item, half-paid, training, item-less, stale OCCUPIED, non-FREE
 * without a session, a refusal after an ended session).
 *
 * On H2 every case also ran base's entity release (`validateSessionAndTableStatus` on the DAO entities, kept here
 * verbatim) on a twin seed and required equal outcomes. TestDb has no entities, so that reference went with the move
 * (step 5 S4m); the outcome each case pins was already the entity release's.
 */
@Tag("testdb")
class ClosingTableReleaseTest {
    private lateinit var db: TestDbScope

    /** A release's outcome: its refusal (`<status> <code>: <message>`), or its cards and the rows it left. */
    private data class Outcome(
        val refusal: String?,
        val cards: List<NotificationDto.TableStatusUpdateDto>,
        val tables: List<String>,
        val sessions: List<String>,
    )

    @Test
    fun `an OPEN item refuses with ZBON_TABLES_OPEN`() =
        twin(seed = {
            val tws = db.seed.tableWithSession("CTROPEN")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)
        }) { outcome ->
            assertEquals("409 ZBON_TABLES_OPEN: Table CTROPEN is occupied by open items - cannot create Z-report", outcome.refusal)
        }

    @Test
    fun `a half-paid session refuses like an open one`() =
        twin(seed = {
            val tws = db.seed.tableWithSession("CTRHALF")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.PAID)
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)
        }) { outcome ->
            assertEquals("409 ZBON_TABLES_OPEN: Table CTRHALF is occupied by open items - cannot create Z-report", outcome.refusal)
        }

    @Test
    fun `an open training session's table refuses with VALIDATION_FAILED`() {
        var sessionId = 0L
        twin(seed = {
            val tws = db.seed.tableWithSession("CTRTRAIN")
            sessionId = tws.sessionId
            training(tws.sessionId)
        }) { outcome ->
            assertEquals("400 VALIDATION_FAILED: Table CTRTRAIN is now occupied by session $sessionId - cannot create Z-report", outcome.refusal)
        }
    }

    @Test
    fun `an item-less session is completed, its table freed and its card returned`() {
        var tableId = 0L
        var sessionId = 0L
        twin(seed = {
            val tws = db.seed.tableWithSession("CTREMPTY")
            tableId = tws.tableId
            sessionId = tws.sessionId
            // A cancelled line keeps no session open.
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.CANCELLED)
        }) { outcome ->
            assertEquals(null, outcome.refusal)
            assertEquals(listOf("$tableId|FREE|∅"), outcome.tables)
            assertEquals(listOf("$sessionId|true|ended|∅"), outcome.sessions)
            val card = outcome.cards.single()
            assertEquals(tableId, card.tableId)
            assertEquals("FREE", card.status)
            assertEquals(sessionId, card.sessionId)
            assertEquals(false, card.isTraining)
            assertEquals(null, card.openAmount)
        }
    }

    @Test
    fun `a stale OCCUPIED table with a completed session is reset`() {
        var tableId = 0L
        var sessionId = 0L
        twin(seed = {
            val tws = db.seed.tableWithSession("CTRSTALE")
            tableId = tws.tableId
            sessionId = tws.sessionId
            db.seed.completeSession(tws.sessionId)
        }) { outcome ->
            assertEquals(null, outcome.refusal)
            assertEquals(emptyList(), outcome.cards)
            assertEquals(listOf("$tableId|FREE|∅"), outcome.tables)
            assertEquals(listOf("$sessionId|true|ended|∅"), outcome.sessions)
        }
    }

    @Test
    fun `a non-FREE table without a session becomes FREE`() {
        var tableId = 0L
        twin(seed = {
            val table = db.seed.table("CTRRES")
            tableId = table.id
            db.seed.setTableStatus(table, TableStatus.RESERVED)
        }) { outcome ->
            assertEquals(null, outcome.refusal)
            assertEquals(emptyList(), outcome.cards)
            assertEquals(listOf("$tableId|FREE|∅"), outcome.tables)
        }
    }

    @Test
    fun `a refusal after an ended session leaves it to the rollback`() =
        twin(seed = {
            db.seed.tableWithSession("CTREMPTY")
            val open = db.seed.tableWithSession("CTROPEN")
            db.seed.orderItemInSession(open.sessionId, ItemStatus.OPEN)
        }) { outcome ->
            assertEquals("409 ZBON_TABLES_OPEN: Table CTROPEN is occupied by open items - cannot create Z-report", outcome.refusal)
        }

    @Test
    fun `an open session on a FREE table that does not point back is ended and its table kept FREE`() {
        var tableId = 0L
        var sessionId = 0L
        twin(seed = {
            val tws = db.seed.tableWithSession("CTRORPHAN")
            tableId = tws.tableId
            sessionId = tws.sessionId
            // The table forgets its session and is FREE again (`RTableRepository.reset`: the two columns the H2 test set).
            db.seed.write { db.seed.repository<RTableRepository>().reset(tws.tableId) }
        }) { outcome ->
            assertEquals(null, outcome.refusal)
            assertEquals(listOf("$tableId|FREE|∅"), outcome.tables)
            assertEquals(listOf("$sessionId|true|ended|∅"), outcome.sessions)
            assertEquals(listOf(sessionId), outcome.cards.map { it.sessionId })
        }
    }

    @Test
    fun `of two sessions with an OPEN item the lower session id is named`() =
        twin(seed = {
            val first = db.seed.tableWithSession("CTRTWO1")
            val second = db.seed.tableWithSession("CTRTWO2")
            db.seed.orderItemInSession(second.sessionId, ItemStatus.OPEN)
            db.seed.orderItemInSession(first.sessionId, ItemStatus.OPEN)
        }) { outcome ->
            assertEquals("409 ZBON_TABLES_OPEN: Table CTRTWO1 is occupied by open items - cannot create Z-report", outcome.refusal)
        }

    @Test
    fun `of two training-occupied tables the lower table id is named`() {
        var firstSession = 0L
        twin(seed = {
            val first = db.seed.tableWithSession("CTRTRN1")
            val second = db.seed.tableWithSession("CTRTRN2")
            firstSession = first.sessionId
            training(second.sessionId)
            training(first.sessionId)
        }) { outcome ->
            assertEquals("400 VALIDATION_FAILED: Table CTRTRN1 is now occupied by session $firstSession - cannot create Z-report", outcome.refusal)
        }
    }

    @Test
    fun `the cards come one per ended session in session id order`() =
        twin(seed = {
            db.seed.tableWithSession("CTRA")
            val b = db.seed.tableWithSession("CTRB")
            db.seed.orderItemInSession(b.sessionId, ItemStatus.PAID)
            db.seed.tableWithSession("CTRC")
            val reserved = db.seed.table("CTRRES")
            db.seed.setTableStatus(reserved, TableStatus.RESERVED)
            db.seed.table("CTRFREE")
        }) { outcome ->
            assertEquals(null, outcome.refusal)
            assertEquals(3, outcome.cards.size, "one card per ended session: ${outcome.cards}")
            assertEquals(outcome.cards.sortedBy { it.sessionId }, outcome.cards, "cards in session id order")
            assertTrue(outcome.tables.all { it.split('|')[1] == "FREE" && it.endsWith("|∅") }, "every table FREE: ${outcome.tables}")
            assertTrue(outcome.sessions.all { it.contains("|true|ended|") }, "every session ended: ${outcome.sessions}")
        }

    // ── harness ─────────────────────────────────────────────────────────────────────────────────

    /** Session [sessionId] becomes a training session (the H2 test's `isTraining = true`; no repository flips it). */
    private fun training(sessionId: Long) = db.seed.rows.update("table_session", mapOf("is_training" to true), mapOf("table_session_id" to sessionId))

    /**
     * Seeds [seed] once, runs the record release in a rolled-back transaction on it and hands its outcome (cards
     * without `timestamp`) to [check]. The name stays from the H2 version, which also ran base's entity release on a
     * twin seed.
     */
    private fun twin(
        seed: () -> Unit,
        check: (Outcome) -> Unit,
    ) = testDbApp(setupData = {
        db = it
        it.seed.shop()
        seed()
    }) { _, _ ->
        val release = db.seed.closingTableRelease()
        check(outcomeOf { release.release() })
    }

    /** Runs [release] in a transaction that is always rolled back, and captures its outcome first. */
    private fun outcomeOf(release: () -> List<NotificationDto.TableStatusUpdateDto>): Outcome =
        db.rolledBack {
            try {
                val cards = release().map { it.copy(timestamp = "") }
                Outcome(refusal = null, cards = cards, tables = tableRows(), sessions = sessionRows())
            } catch (e: PosException) {
                Outcome(refusal = "${e.httpStatus.value} ${e.code}: ${e.message}", cards = emptyList(), tables = emptyList(), sessions = emptyList())
            }
        }

    /** `<id>|<status>|<current session or ∅>` of every table, by id, inside the release's transaction. */
    private fun tableRows(): List<String> =
        db.engine
            .inTransactionStrings(
                "SELECT table_id || '|' || table_status || '|' || COALESCE(CAST(current_table_session_id AS TEXT), '∅') " +
                    "FROM r_table ORDER BY table_id",
            ).map { checkNotNull(it) }

    /** `<id>|<completed>|<ended or open>|<zbon or ∅>` of every session, by id, inside the release's transaction. */
    private fun sessionRows(): List<String> =
        db.engine
            .inTransactionStrings(
                "SELECT table_session_id || '|' || CAST(completed AS TEXT) || '|' || " +
                    "CASE WHEN end_time IS NULL THEN 'open' ELSE 'ended' END || '|' || COALESCE(CAST(zbon_id AS TEXT), '∅') " +
                    "FROM table_session ORDER BY table_session_id",
            ).map { checkNotNull(it) }
}
