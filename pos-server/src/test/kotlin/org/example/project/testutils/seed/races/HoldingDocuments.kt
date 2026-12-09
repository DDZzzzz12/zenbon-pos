package org.example.project.testutils.seed.races

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.JdbcCursor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.core.domain.dto.document.DocumentSummaryDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.locks.FiscalLocks
import org.example.project.db.DatabaseEngine
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.RenderedDocument
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import java.util.Collections
import java.util.UUID

/**
 * `testutils.HoldingKassenbuchDocuments` on an engine (step 5 S4o): the production [KassenbuchDocuments] ([delegate]);
 * after [holdNext], the next Eigenbeleg written at the named [Site] waits for the test inside the writer's locked
 * transaction. What it reads there (the isolation, the backends granted `CASH_LEDGER`) it reads through the engine's
 * driver, on the transaction the writer is in, where the old one asked Exposed's `TransactionManager.current()`.
 *
 * - [Site.RECORD_EIGENBELEG]: `recordEigenbeleg`, for the transfer, its reversal, the cash-book close and the Z-Bon's
 *   in-closing writers, which all render before their lock and record under it. Non-suspend and inside the locked
 *   `tx.run`, so it is held with a blocking latch, safe because the writers run on `Dispatchers.IO`.
 *
 * **Hold-point rule.** The hold must stay inside the writer's locked region (after it took `CASH_LEDGER`, before it
 * commits): that is what makes a second writer wait on the lock. A hold outside it makes
 * [LedgerRaces.awaitWaiters] fail, because the second writer books during the hold; that means the hold is misplaced,
 * not that the case is wrong. `renderEigenbeleg` is never a site: a render runs before the writer's lock.
 */
class HoldingDocuments(
    private val engine: DatabaseEngine,
) : KassenbuchDocuments {
    lateinit var delegate: KassenbuchDocuments

    /** Where a hold waits. */
    enum class Site { RECORD_EIGENBELEG, }

    /** One held call: [entered] completes when it starts, it proceeds once [release] completes. */
    class Hold(
        val site: Site,
    ) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    /** The backend a held call ran on, and the backends `pg_locks` showed granted `CASH_LEDGER` at that moment. */
    data class LockView(
        val backend: Int,
        val cashLedgerHolders: List<Int>,
    )

    @Volatile private var hold: Hold? = null

    @Volatile private var failure: Site? = null

    /** The transaction isolation of each held call, as Postgres reports it (`read committed`, `repeatable read`). */
    val isolations: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** One [LockView] per held call. */
    val lockViews: MutableList<LockView> = Collections.synchronizedList(mutableListOf())

    /** The Beleg-Nr each recorded Eigenbeleg prints, by its `documents` id. */
    val recordedBelegNrs: MutableMap<Long, String> = Collections.synchronizedMap(mutableMapOf())

    fun holdNext(site: Site): Hold = Hold(site).also { hold = it }

    /** The next call at [site] throws an [IllegalStateException] inside the writer's locked transaction. */
    fun failNext(site: Site) {
        failure = site
    }

    /** Drops a hold or a failure no call consumed, so it cannot leak into the next case. */
    fun clearHold() {
        hold = null
        failure = null
        beforeRender = null
    }

    private fun failIfPending(site: Site) {
        if (failure != site) return
        failure = null
        throw IllegalStateException("injected failure at $site, inside the writer's locked transaction")
    }

    /** The pending hold, taken, when it is for [site]; notes the isolation and completes `entered`. */
    private fun take(site: Site): Hold? {
        val held = hold?.takeIf { it.site == site } ?: return null
        hold = null
        isolations += inTransaction("SELECT current_setting('transaction_isolation')") { it.getString(1) }.single()
        lockViews += lockView()
        held.entered.complete(Unit)
        return held
    }

    /** This transaction's backend and the backends granted `CASH_LEDGER` (a bigint advisory key) right now. */
    private fun lockView(): LockView {
        val key = FiscalLocks.CASH_LEDGER.id
        val backend = inTransaction("SELECT pg_backend_pid()") { it.getInt(1) }.single()
        val holders =
            inTransaction(
                "SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND classid = ${key ushr 32} AND objid = ${key and 0xFFFFFFFFL} " +
                    "AND objsubid = 1 AND granted AND database = (SELECT oid FROM pg_database WHERE datname = current_database()) ORDER BY pid",
            ) { it.getInt(1) }
        return LockView(backend, holders)
    }

    /** Rows of [sql] on the transaction open on this thread; fails when none is open (the hold is then misplaced). */
    private fun <T> inTransaction(
        sql: String,
        row: (java.sql.ResultSet) -> T,
    ): List<T> {
        check(engine.transactor.isInTransaction()) { "a hold's read needs the writer's open transaction on this thread" }
        return engine.driver
            .executeQuery(
                null,
                sql,
                { cursor ->
                    val rs = (cursor as JdbcCursor).resultSet
                    val rows = mutableListOf<T>()
                    while (cursor.next().value) rows += row(rs)
                    QueryResult.Value(rows)
                },
                0,
            ).value
    }

    /** Runs first in the next render, once, when set: a render runs with no lock held, so the hook may book. */
    @Volatile var beforeRender: (suspend () -> Unit)? = null

    /** Never held: a render runs before the writer's lock. [beforeRender] runs first, once. */
    override suspend fun renderEigenbeleg(content: EigenbelegContent): RenderedEigenbeleg {
        beforeRender?.also { beforeRender = null }?.invoke()
        return delegate.renderEigenbeleg(content)
    }

    override fun recordEigenbeleg(rendered: RenderedEigenbeleg): Long {
        // Blocking on purpose: this runs inside the locked, non-suspend tx.run on Dispatchers.IO.
        failIfPending(Site.RECORD_EIGENBELEG)
        take(Site.RECORD_EIGENBELEG)?.let { runBlocking { withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { it.release.await() } } }
        return delegate.recordEigenbeleg(rendered).also { recordedBelegNrs[it] = rendered.content.belegNr }
    }

    override suspend fun renderZBonReport(zBon: ZBonDto.ZBonResponseDto): RenderedDocument = delegate.renderZBonReport(zBon)

    override fun recordZBonReport(
        rendered: RenderedDocument,
        employeeId: UUID,
        kassenbuchHeaderId: Long?,
    ): Long = delegate.recordZBonReport(rendered, employeeId, kassenbuchHeaderId)

    override suspend fun copyDocument(
        sourceDocumentId: Long,
        copiedBy: UUID,
    ): Long = delegate.copyDocument(sourceDocumentId, copiedBy)

    override suspend fun documentBytes(documentId: Long): ByteArray = delegate.documentBytes(documentId)

    override fun documentExists(documentId: Long): Boolean = delegate.documentExists(documentId)

    override fun linkedDocumentOf(documentId: Long?): DocumentSummaryDto? = delegate.linkedDocumentOf(documentId)

    override fun storedZBonReportId(linkedDocumentIds: List<Long>): Long? = delegate.storedZBonReportId(linkedDocumentIds)

    override fun zBonReportPdf(zBon: ZBonDto.ZBonResponseDto): ByteArray = delegate.zBonReportPdf(zBon)

    override fun kassenmeldungPdf(data: ShopConfigurationDto.KassenMeldungResponseDto): ByteArray = delegate.kassenmeldungPdf(data)
}
