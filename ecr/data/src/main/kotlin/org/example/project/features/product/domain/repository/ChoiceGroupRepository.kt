package org.example.project.features.product.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.ChoiceGroupOptionRecord
import org.example.project.features.product.domain.models.ChoiceGroupRecord
import org.example.project.features.product.domain.models.NewChoiceGroupOption

/**
 * Choice groups (`choice_group`) and their option placements (`choice_group_option`). Plain data
 * access: never opens a transaction (the calling service owns it) and never throws a business error;
 * "not found" is a return value.
 */
interface ChoiceGroupRepository {
    /** Groups ordered by id; inactive ones only when [includeInactive]. */
    fun list(includeInactive: Boolean): List<ChoiceGroupRecord>

    fun findById(id: Int): ChoiceGroupRecord?

    /** The known groups among [ids]; unknown ids are absent, an empty set answers empty. */
    fun findByIds(ids: Collection<Int>): Map<Int, ChoiceGroupRecord>

    fun create(change: ChoiceGroupChange): ChoiceGroupRecord

    /** Writes every field and stamps `updated_at`; null for an unknown [id]. */
    fun update(
        id: Int,
        change: ChoiceGroupChange,
    ): ChoiceGroupRecord?

    /**
     * Deactivates the group, stamps it and unbinds it from every product: left behind, each product
     * would keep listing a group that no longer exists. False for an unknown [id].
     */
    fun softDelete(id: Int): Boolean

    /** Groups (active or not) changed strictly after [since], ordered by `updated_at`, then id. */
    fun updatedAfter(since: LocalDateTime): List<ChoiceGroupRecord>

    /** The group's placements, by `sort_position`, then option id, whatever their extra's state. */
    fun options(groupId: Int): List<ChoiceGroupOptionRecord>

    /** [options] for each of [groupIds] that has any; unknown or empty groups are absent. */
    fun optionsOf(groupIds: Collection<Int>): Map<Int, List<ChoiceGroupOptionRecord>>

    /** Replaces the group's placements with [options], each stamped now. */
    fun replaceOptions(
        groupId: Int,
        options: List<NewChoiceGroupOption>,
    )

    /**
     * Active choice groups that would be left with fewer offered options than their
     * `minSelections` if the extra [optionId] stopped being offered (deleted or deactivated),
     * ordered by name, then id.
     *
     * An option counts as offered while its extra is active; the configurator picks distinct
     * options, so a required group with fewer offered options than its minimum can never be
     * satisfied and makes every product carrying it unorderable (admin21 NOTE-c21).
     */
    fun groupsBrokenByWithdrawingOption(optionId: Int): List<ChoiceGroupRecord>

    /**
     * Bumps `updated_at` of every group placing [optionId], so a delta sync re-delivers those
     * groups after the option's extra changed state. Returns their ids, ascending.
     */
    fun touchGroupsContainingOption(optionId: Int): List<Int>
}
