package org.example.project.features.product.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.Choice_group
import org.example.project.ecr.db.Choice_group_option
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.ChoiceGroupOptionRecord
import org.example.project.features.product.domain.models.ChoiceGroupRecord
import org.example.project.features.product.domain.models.NewChoiceGroupOption
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [ChoiceGroupRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of queries (`ChoiceGroup.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class ChoiceGroupRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : ChoiceGroupRepository {
    private val queries = EcrDatabases.create(engine.driver).choiceGroupQueries

    override fun list(includeInactive: Boolean): List<ChoiceGroupRecord> {
        val rows = if (includeInactive) queries.selectAll() else queries.selectActive()
        return rows.executeAsList().map { it.toRecord() }
    }

    override fun findById(id: Int): ChoiceGroupRecord? = queries.selectById(id.toLong()).executeAsOneOrNull()?.toRecord()

    override fun findByIds(ids: Collection<Int>): Map<Int, ChoiceGroupRecord> {
        if (ids.isEmpty()) return emptyMap()
        return queries
            .selectByIds(ids.distinct().map { it.toLong() })
            .executeAsList()
            .map { it.toRecord() }
            .associateBy { it.id }
    }

    override fun create(change: ChoiceGroupChange): ChoiceGroupRecord {
        queries.insert(
            change.name,
            change.enName,
            change.chName,
            change.minSelections.toLong(),
            change.maxSelections.toLong(),
            change.isActive,
            now(),
        )
        return reread(engine.sql.lastInsertId().toInt())
    }

    override fun update(
        id: Int,
        change: ChoiceGroupChange,
    ): ChoiceGroupRecord? {
        if (findById(id) == null) return null
        queries.update(
            name = change.name,
            enName = change.enName,
            chName = change.chName,
            minSelections = change.minSelections.toLong(),
            maxSelections = change.maxSelections.toLong(),
            isActive = change.isActive,
            updatedAt = now(),
            id = id.toLong(),
        )
        return reread(id)
    }

    override fun softDelete(id: Int): Boolean {
        if (findById(id) == null) return false
        queries.deactivate(updatedAt = now(), id = id.toLong())
        queries.deleteProductLinks(id.toLong())
        return true
    }

    override fun updatedAfter(since: LocalDateTime): List<ChoiceGroupRecord> = queries.selectUpdatedAfter(since = since).executeAsList().map { it.toRecord() }

    override fun options(groupId: Int): List<ChoiceGroupOptionRecord> = queries.selectOptions(groupId.toLong()).executeAsList().map { it.toRecord() }

    override fun optionsOf(groupIds: Collection<Int>): Map<Int, List<ChoiceGroupOptionRecord>> {
        if (groupIds.isEmpty()) return emptyMap()
        return queries
            .selectOptionsOf(groupIds.distinct().map { it.toLong() })
            .executeAsList()
            .map { it.toRecord() }
            .groupBy { it.groupId }
    }

    override fun replaceOptions(
        groupId: Int,
        options: List<NewChoiceGroupOption>,
    ) {
        queries.deleteOptions(groupId.toLong())
        val stamp = now()
        options.forEach { option ->
            queries.insertOption(
                groupId.toLong(),
                option.optionId.toLong(),
                option.priceDelta,
                option.sortPosition.toLong(),
                option.isDefault,
                stamp,
            )
        }
    }

    /** Sorted by name in Kotlin (code-point order, as before on every engine), then id. */
    override fun groupsBrokenByWithdrawingOption(optionId: Int): List<ChoiceGroupRecord> =
        queries
            .selectBrokenByWithdrawing(optionId.toLong())
            .executeAsList()
            .map { it.toRecord() }
            .sortedWith(compareBy<ChoiceGroupRecord> { it.name }.thenBy { it.id })

    override fun touchGroupsContainingOption(optionId: Int): List<Int> {
        val groupIds = queries.selectGroupIdsPlacing(optionId.toLong()).executeAsList()
        if (groupIds.isEmpty()) return emptyList()
        queries.touch(updatedAt = now(), ids = groupIds)
        return groupIds.map { it.toInt() }
    }

    private fun reread(id: Int): ChoiceGroupRecord = checkNotNull(findById(id)) { "Choice group $id vanished after its write" }

    private fun Choice_group.toRecord() =
        ChoiceGroupRecord(
            id = id.toInt(),
            name = name,
            enName = en_name,
            chName = ch_name,
            minSelections = min_selections.toInt(),
            maxSelections = max_selections.toInt(),
            isActive = is_active,
            updatedAt = updated_at,
        )

    private fun Choice_group_option.toRecord() =
        ChoiceGroupOptionRecord(
            groupId = group_id.toInt(),
            optionId = option_id.toInt(),
            priceDelta = price_delta,
            sortPosition = sort_position.toInt(),
            isDefault = is_default,
            updatedAt = updated_at,
        )
}
