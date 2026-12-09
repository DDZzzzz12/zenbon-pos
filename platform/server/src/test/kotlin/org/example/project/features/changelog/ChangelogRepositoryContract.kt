package org.example.project.features.changelog

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.example.project.db.DatabaseEngine
import org.example.project.features.changelog.data.repository.ChangelogRepositoryImpl
import org.example.project.features.changelog.domain.models.ChangelogReleaseRecord
import org.example.project.features.changelog.domain.repository.ChangelogRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Behaviour [ChangelogRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the platform schema per test through [newEngine]. Rows are seeded with raw SQL through
 * the engine driver, as a release-marker migration would write them (the repository is read-only).
 */
abstract class ChangelogRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ChangelogRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ChangelogRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private val notes = ListSerializer(String.serializer())

    /** Inserts a release; the date/applied/created columns are left to the database defaults. */
    private fun seed(
        version: String,
        highlights: List<String> = listOf("h-$version"),
        knownIssues: List<String> = emptyList(),
    ) = write {
        val json = Json.encodeToString(notes, highlights)
        val issues = Json.encodeToString(notes, knownIssues)
        engine.driver.execute(
            null,
            "INSERT INTO changelog_release(release_version, title_en, title_de, title_zh, summary_en, summary_de, summary_zh, " +
                "highlights_en, highlights_de, highlights_zh, known_issues_en, known_issues_de, known_issues_zh) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            13,
        ) {
            bindString(0, version)
            bindString(1, "en $version")
            bindString(2, "de $version")
            bindString(3, "zh $version")
            bindString(4, "sum en")
            bindString(5, "sum de")
            bindString(6, "sum zh")
            listOf(json, json, json, issues, issues, issues).forEachIndexed { i, v -> bindString(7 + i, v) }
        }
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run(write = false, block = block) }

    private fun list(
        page: Int,
        size: Int,
    ): List<ChangelogReleaseRecord> = read { repository.list(page, size) }

    @Test
    fun `an empty table counts zero and lists nothing`() {
        assertEquals(0L, read { repository.count() })
        assertTrue(list(0, 10).isEmpty())
    }

    @Test
    fun `releases come newest version first by version number and count matches`() {
        // Text order would give 1.9.0 > 1.10.0 > 1.1.5 and 1.0.9 > 1.0.11 > 1.0.10; versions compare numerically.
        listOf("1.0.9", "1.0.11", "1.1.5", "1.0.10", "1.10.0", "1.9.0").forEach { seed(it) }

        assertEquals(6L, read { repository.count() })
        assertEquals(
            listOf("1.10.0", "1.9.0", "1.1.5", "1.0.11", "1.0.10", "1.0.9"),
            list(0, 10).map { it.releaseVersion },
        )
    }

    @Test
    fun `paging follows the version order, not the text order`() {
        seed("1.0.9")
        seed("1.0.10")
        seed("1.0.11")

        assertEquals(listOf("1.0.11"), list(0, 1).map { it.releaseVersion })
        assertEquals(listOf("1.0.10", "1.0.9"), list(1, 1).map { it.releaseVersion } + list(2, 1).map { it.releaseVersion })
        assertTrue(list(3, 1).isEmpty())
    }

    @Test
    fun `paging skips the earlier pages`() {
        seed("1.0.10")
        seed("1.0.11")
        seed("1.0.12")

        assertEquals(listOf("1.0.10"), list(1, 2).map { it.releaseVersion })
        assertEquals(listOf("1.0.12", "1.0.11"), list(0, 2).map { it.releaseVersion })
        assertTrue(list(2, 2).isEmpty())
    }

    @Test
    fun `json note lists round-trip including unicode and empty entries`() {
        val tricky = listOf("Ä ö", "zh 中文", "")
        seed("1.0.10", highlights = tricky, knownIssues = emptyList())

        val row = list(0, 10).single()
        assertEquals(tricky, row.highlightsEn)
        assertEquals(tricky, row.highlightsDe)
        assertEquals(tricky, row.highlightsZh)
        assertEquals(emptyList(), row.knownIssuesEn)
        assertEquals(emptyList(), row.knownIssuesDe)
        assertEquals(emptyList(), row.knownIssuesZh)
    }

    @Test
    fun `database defaults for the date columns read back`() {
        seed("1.0.10")

        val row = list(0, 10).single()
        // Non-null by type; asserting the year guards against an epoch/zero default or a misparsed text.
        assertTrue(row.releaseDate.year >= 2026, "release_date ${row.releaseDate}")
        assertTrue(row.appliedAt.year >= 2026, "applied_at ${row.appliedAt}")
        assertTrue(row.createdAt.year >= 2026, "created_at ${row.createdAt}")
        assertEquals("current_user", row.appliedBy)
    }
}
