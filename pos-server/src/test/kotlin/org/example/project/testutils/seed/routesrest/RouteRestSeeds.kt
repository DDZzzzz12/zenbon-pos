package org.example.project.testutils.seed.routesrest

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.reservation.ReservationStatus
import org.example.project.core.domain.enums.scheduler.JobFrequency
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.core.domain.enums.setup.StartPageTarget
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.reservation.domain.models.NewReservation
import org.example.project.features.reservation.domain.models.ReservationChange
import org.example.project.features.reservation.domain.models.ReservationRecord
import org.example.project.features.reservation.domain.models.ReservationTableAssignmentRecord
import org.example.project.features.reservation.domain.repository.ReservationRepository
import org.example.project.features.reservation.domain.repository.ReservationTableAssignmentRepository
import org.example.project.features.scheduler.domain.models.ScheduledJob
import org.example.project.features.scheduler.domain.repository.ScheduledJobRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.table.domain.repository.CombinableTablesRepository
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.platform.firstShopId
import java.time.Instant
import java.util.UUID

// Fixtures the remaining route tests (step 5 S4n) took from `TestData` and no shared TestSeed helper covers yet.

/**
 * `TestData.createReservation`: a reservation by [employee] through `ReservationRepository.create`; a [status] other
 * than CONFIRMED is set by a following `update`, as the old fixture did.
 */
fun TestSeed.reservation(
    employee: EmployeeRecord,
    guestName: String = "Test Guest",
    guestPhone: String? = "123456",
    partySize: Int = 4,
    reservationDate: LocalDate = LocalDate(2026, 3, 20),
    reservationTime: LocalTime = LocalTime(18, 0),
    durationMinutes: Int? = 120,
    status: ReservationStatus = ReservationStatus.CONFIRMED,
    tableGroups: Int = 1,
    maxTablesPerGroup: Int? = null,
    locationPreference: String? = null,
): ReservationRecord {
    val reservations = repository<ReservationRepository>()
    return write {
        val created =
            reservations.create(
                NewReservation(
                    customerId = null,
                    guestName = guestName,
                    guestPhone = guestPhone,
                    partySize = partySize,
                    reservationDate = reservationDate,
                    reservationTime = reservationTime,
                    durationMinutes = durationMinutes,
                    notes = null,
                    createdBy = employee.id,
                    tableGroups = tableGroups,
                    maxTablesPerGroup = maxTablesPerGroup,
                    locationPreference = locationPreference,
                ),
            )
        if (status == ReservationStatus.CONFIRMED) {
            created
        } else {
            val change =
                ReservationChange(
                    customerId = null,
                    guestName = guestName,
                    guestPhone = guestPhone,
                    partySize = partySize,
                    reservationDate = reservationDate,
                    reservationTime = reservationTime,
                    durationMinutes = durationMinutes,
                    notes = null,
                    status = status,
                    updatedBy = null,
                    tableGroups = tableGroups,
                    maxTablesPerGroup = maxTablesPerGroup,
                    locationPreference = locationPreference,
                )
            checkNotNull(reservations.update(created.id, change))
        }
    }
}

/** `TestData.createTableAssignment`: table [tableId] assigned to reservation [reservationId] (`ReservationTableAssignmentRepository.create`). */
fun TestSeed.tableAssignment(
    reservationId: Long,
    tableId: Long,
    groupNumber: Int = 1,
    assignedBy: EmployeeRecord,
): ReservationTableAssignmentRecord {
    val assignments = repository<ReservationTableAssignmentRepository>()
    return write { assignments.create(reservationId, tableId, groupNumber, assignedBy.id) }
}

/** `TestData.createCombinablePair`: tables [tableAId] and [tableBId] combinable, the existing partners of [tableAId] kept. */
fun TestSeed.combinablePair(
    tableAId: Long,
    tableBId: Long,
) {
    val pairs = repository<CombinableTablesRepository>()
    write { pairs.setPartners(tableAId, pairs.getPartners(tableAId) + tableBId) }
}

/** `TestData.createTable(..., isActive = false)`: table [id] deactivated (`RTableRepository.deactivate`). */
fun TestSeed.deactivateTable(id: Long) {
    val tables = repository<RTableRepository>()
    check(write { tables.deactivate(id) }) { "no table $id" }
}

/** `TestData.createProduct(..., isActive = false)`: product [id] deactivated (`ProductRepository.deactivate`). */
fun TestSeed.deactivateProduct(id: Long) {
    val products = repository<ProductRepository>()
    check(write { products.deactivate(id) }) { "no product $id" }
}

/** `TestData.createScheduledJob`: a daily 03:00 job of [type] (`ScheduledJobRepository.create`). */
fun TestSeed.scheduledJob(
    type: ScheduledJobType = ScheduledJobType.ENTRY_LOG_RETENTION,
    enabled: Boolean = false,
    nextRunAt: Instant = Instant.now().plusSeconds(3600),
): ScheduledJob {
    val jobs = repository<ScheduledJobRepository>()
    val now = Instant.now()
    return write {
        jobs.create(
            ScheduledJob(
                id = UUID.randomUUID(),
                name = "Test ${type.name}",
                type = type,
                enabled = enabled,
                frequency = JobFrequency.DAILY,
                timeOfDay = "03:00",
                dayOfWeek = null,
                dayOfMonth = null,
                parametersJson = "{}",
                timezone = "Europe/Berlin",
                nextRunAt = nextRunAt,
                lastRunAt = null,
                lastStatus = null,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }
}

/** `TestData.setApiDocsEnabled`: API_DOCS_ENABLED on the first shop, then the cache refreshed (needs the app's Koin on this engine). */
fun TestSeed.setApiDocsEnabled(enabled: Boolean) = writeWebAccess(ConfigKey.API_DOCS_ENABLED, enabled)

/** `TestData.setStartPageDefault`: START_PAGE_DEFAULT on the first shop, then the cache refreshed (needs the app's Koin on this engine). */
fun TestSeed.setStartPageDefault(target: StartPageTarget) = writeWebAccess(ConfigKey.START_PAGE_DEFAULT, target.wire)

private fun TestSeed.writeWebAccess(
    key: ConfigKey,
    value: Any,
) {
    setting(firstShopId(), key, value)
    runBlocking { ShopConfigurationManager.refreshConfiguration() }
}

/**
 * `TestData.createChangelogRelease`: a `changelog_release` row as a release-marker migration inserts it, unless that
 * version is already there. No repository writes one, and the key is the version rather than a generated id, so it
 * goes over plain JDBC instead of the row builder.
 */
fun TestDbScope.changelogRelease(
    releaseVersion: String = "1.0.10",
    titleEn: String = "Version 1.0.10",
    summaryEn: String = "Release notes for 1.0.10",
    highlightsEn: List<String> = listOf("Kassenbuch import"),
    knownIssuesEn: List<String> = listOf("DSFinV-K queue drain"),
) {
    val highlights = jsonArray(highlightsEn)
    val knownIssues = jsonArray(knownIssuesEn)
    val now = java.time.LocalDateTime.now()
    val values =
        listOf(releaseVersion, now, titleEn, titleEn, titleEn, summaryEn, summaryEn, summaryEn) +
            listOf(highlights, highlights, highlights, knownIssues, knownIssues, knownIssues, now)
    db.dataSource.connection.use { connection ->
        connection.prepareStatement(CHANGELOG_INSERT).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }
}

private val CHANGELOG_INSERT =
    """
    INSERT INTO changelog_release (release_version, release_date, title_en, title_de, title_zh, summary_en, summary_de,
        summary_zh, highlights_en, highlights_de, highlights_zh, known_issues_en, known_issues_de, known_issues_zh, applied_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?)
    ON CONFLICT (release_version) DO NOTHING
    """.trimIndent()

private fun jsonArray(values: List<String>): String = JsonArray(values.map { JsonPrimitive(it) }).toString()
