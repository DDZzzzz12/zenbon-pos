package org.example.project.features.product.data.service

import org.example.project.core.domain.dto.product.ChoiceGroupDto
import org.example.project.features.product.domain.models.ChoiceGroupOptionRecord
import org.example.project.features.product.domain.models.ChoiceGroupRecord
import org.example.project.features.product.domain.models.ProductExtrasRecord
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository

/**
 * The one mapping of a choice group to its response, shared by the choice-group and the product-link
 * services. Batched: one option query and one extras query per response list, whatever its size.
 * Not suspending; it runs inside the caller's transaction.
 *
 * A deleted (soft, `is_active` false) extra is no longer offered: it leaves the group's option list
 * here, in the admin editor and in the till configurator alike (admin21 NOTE-c21). The placement row
 * is kept until the group is saved again, so reactivating the extra before that brings the option back.
 */
class ChoiceGroupResponseAssembler(
    private val groups: ChoiceGroupRepository,
    private val extras: ProductExtrasRepository,
) {
    fun toResponse(
        group: ChoiceGroupRecord,
        currency: String,
    ): ChoiceGroupDto.ChoiceGroupResponseDto = toResponses(listOf(group), currency).single()

    /** Responses for [groups], in their order; [currency] is resolved once per request by the caller. */
    fun toResponses(
        groups: List<ChoiceGroupRecord>,
        currency: String,
    ): List<ChoiceGroupDto.ChoiceGroupResponseDto> {
        if (groups.isEmpty()) return emptyList()
        val optionsByGroup = this.groups.optionsOf(groups.map { it.id })
        val extrasById = extras.findByIds(optionsByGroup.values.flatten().map { it.optionId })
        return groups.map { group ->
            val options = optionsByGroup[group.id].orEmpty().mapNotNull { option -> option.toResponse(extrasById[option.optionId]) }
            group.toResponse(options, currency)
        }
    }

    private fun ChoiceGroupOptionRecord.toResponse(extra: ProductExtrasRecord?): ChoiceGroupDto.OptionResponseDto? {
        if (extra == null || !extra.isActive) return null
        return ChoiceGroupDto.OptionResponseDto(
            optionId = optionId,
            name = extra.name,
            en = extra.enName,
            ch = extra.chName,
            priceDelta = priceDelta.toPlainString(),
            sortPosition = sortPosition,
            isDefault = isDefault,
            linkedProductId = extra.linkedProductId,
        )
    }

    private fun ChoiceGroupRecord.toResponse(
        options: List<ChoiceGroupDto.OptionResponseDto>,
        currency: String,
    ) = ChoiceGroupDto.ChoiceGroupResponseDto(
        id = id,
        name = name,
        en = enName,
        ch = chName,
        minSelections = minSelections,
        maxSelections = maxSelections,
        isActive = isActive,
        updatedAt = updatedAt.toString(),
        options = options,
        currency = currency,
    )
}
