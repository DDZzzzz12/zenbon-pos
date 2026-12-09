package org.example.project.features.changelog.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.utils.SemanticVersion
import org.example.project.db.DatabaseEngine
import org.example.project.features.changelog.domain.models.ChangelogReleaseRecord
import org.example.project.features.changelog.domain.repository.ChangelogRepository
import org.example.project.platform.db.PlatformDatabases

/**
 * [ChangelogRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Plain data access: never opens a
 * transaction (the service runs it inside `Transactor.run`).
 *
 * Releases come newest version first by [SemanticVersion] (numeric segments: 1.10.0 > 1.9.0, 1.0.11 >
 * 1.0.9), identically on every engine; text order is wrong for versions and engine-dependent. The sort
 * and the paging run in memory over all rows: there is one row per release. A `release_version` that is
 * not a version sorts after every version; ties (equal versions, or two non-versions) fall back to
 * descending text so the order is total.
 */
class ChangelogRepositoryImpl(
    engine: DatabaseEngine,
) : ChangelogRepository {
    private val queries = PlatformDatabases.create(engine.driver).changelogReleaseQueries

    override fun list(
        page: Int,
        size: Int,
    ): List<ChangelogReleaseRecord> {
        require(page >= 0 && size >= 0) { "page and size must not be negative: page=$page size=$size" }
        val offset = page.toLong() * size
        return queries
            .selectAll(mapper = ::toRecord)
            .executeAsList()
            .sortedWith(NEWEST_FIRST)
            .asSequence()
            .drop(offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .take(size)
            .toList()
    }

    override fun count(): Long = queries.countAll().executeAsOne()

    @Suppress("LongParameterList")
    private fun toRecord(
        releaseVersion: String,
        releaseDate: LocalDateTime,
        titleEn: String,
        titleDe: String,
        titleZh: String,
        summaryEn: String,
        summaryDe: String,
        summaryZh: String,
        highlightsEn: List<String>,
        highlightsDe: List<String>,
        highlightsZh: List<String>,
        knownIssuesEn: List<String>,
        knownIssuesDe: List<String>,
        knownIssuesZh: List<String>,
        appliedAt: LocalDateTime,
        appliedBy: String,
        createdAt: LocalDateTime,
    ) = ChangelogReleaseRecord(
        releaseVersion = releaseVersion,
        releaseDate = releaseDate,
        titleEn = titleEn,
        titleDe = titleDe,
        titleZh = titleZh,
        summaryEn = summaryEn,
        summaryDe = summaryDe,
        summaryZh = summaryZh,
        highlightsEn = highlightsEn,
        highlightsDe = highlightsDe,
        highlightsZh = highlightsZh,
        knownIssuesEn = knownIssuesEn,
        knownIssuesDe = knownIssuesDe,
        knownIssuesZh = knownIssuesZh,
        appliedAt = appliedAt,
        appliedBy = appliedBy,
        createdAt = createdAt,
    )

    private companion object {
        val NEWEST_FIRST: Comparator<ChangelogReleaseRecord> =
            compareBy<ChangelogReleaseRecord, SemanticVersion?>(nullsFirst(naturalOrder())) { SemanticVersion.parse(it.releaseVersion) }
                .reversed()
                .then(compareByDescending { it.releaseVersion })
    }
}
