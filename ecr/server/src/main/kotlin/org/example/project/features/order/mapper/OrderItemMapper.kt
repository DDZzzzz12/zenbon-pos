/**
 * Order-line to DTO mapping functions.
 *
 * The DTOs are built from [OrderLineView]s (an `OrderItemRecord` converts with `toLineView`).
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.order.mapper

import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.product.ProductDto
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.formatter.toFormattedDouble
import java.math.BigDecimal

/**
 * Converts one order line to OrderItemResponseDto.
 */
fun OrderLineView.toOrderItemResponseDto(): OrderItemDto.OrderItemResponseDto =
    OrderItemDto.OrderItemResponseDto(
        orderItemIds = listOf(this.id),
        ordersId = this.orderId?.let { setOf(it) } ?: emptySet(),
        product =
            ProductDto.OrderItemProductDto(
                productId = this.productId,
                productNumber = this.productNumber,
                productName = this.productName,
                productType = this.productType.name,
            ),
        unitPrice = formatDecimal(this.unitPrice),
        finalPrice = formatDecimal(this.finalPrice),
        // Per-unit CHARGED gross (finalPrice) un-rounded so the Bestellung-V1 signer truncates
        // it to 2dp (TSER-6); NOT formatDecimal (HALF_UP) which would pre-round it.
        chargedUnitPrice = this.finalPrice.toPlainString(),
        itemStatus = this.itemStatus.name,
        vatClass = this.vatId,
        vatRate = formatDecimal(this.vatRate),
        discount = toFormattedDouble(this.discount),
        customPrice = this.customPrice,
        takeAway = this.takeAway,
        transferred = this.transferred,
        sideNotes = this.sideNotes,
        extras = this.extras.map { it.toSelectedOptionDto() }.ifEmpty { null },
        quantity = 1, // Single item has quantity 1
    )

/**
 * Converts a list of order lines to grouped OrderItemResponseDto list.
 * Groups items by identical properties (except ID) and calculates quantity.
 */
@JvmName("toGroupedOrderLineResponseDto")
fun List<OrderLineView>.toGroupedOrderItemResponseDto(): List<OrderItemDto.OrderItemResponseDto> =
    this
        .groupBy { item ->
            // Create a grouping key based on all properties except ID
            GroupingKey(
                productId = item.productId,
                unitPrice = item.unitPrice,
                // Key on the CHARGED per-unit price (finalPrice = base+extras after discount) so two
                // items with the same base/extras but different discount never collapse into one line
                // and get signed with a single representative's charged price (audit TSER-6).
                finalPrice = item.finalPrice,
                itemStatus = item.itemStatus.name,
                vatClass = item.vatClass,
                vatRate = item.vatRate,
                customPrice = item.customPrice,
                takeAway = item.takeAway,
                transferred = item.transferred,
                sideNotes = item.sideNotes,
                extras =
                    item.extras.map { ie ->
                        // groupId is part of the identity, not decoration: the same option in two groups
                        // carries two different deltas, so two lines that agree on everything else must
                        // still not collapse into one representative.
                        "${ie.optionId}|${ie.name}|${ie.priceDelta.toPlainString()}|${ie.groupName}|${ie.groupId}|${ie.quantity}"
                    },
            )
        }.map { (groupingKey, groupedItems) ->
            // Take the first item as representative for the group
            val representative = groupedItems.first()

            OrderItemDto.OrderItemResponseDto(
                orderItemIds = groupedItems.map { it.id },
                ordersId = groupedItems.mapNotNull { it.orderId }.toSet(),
                product =
                    ProductDto.OrderItemProductDto(
                        productId = representative.productId,
                        productNumber = representative.productNumber,
                        productName = representative.productName,
                        en = representative.productEnName,
                        ch = representative.productChName,
                        productType = representative.productType.name,
                    ),
                unitPrice = formatDecimal(representative.unitPrice),
                finalPrice =
                    formatDecimal(
                        representative.finalPrice
                            .multiply(groupedItems.size.toBigDecimal()),
                    ),
                // Per-unit CHARGED gross for the Bestellung-V1 signer (TSER-6): the representative's
                // finalPrice (single unit), un-rounded so the signer truncates it to 2dp. Distinct
                // from the LINE-TOTAL `finalPrice` above (×quantity). GroupingKey now keys on
                // finalPrice, so every item in a group shares this exact charged price.
                chargedUnitPrice = representative.finalPrice.toPlainString(),
                itemStatus = representative.itemStatus.name,
                vatClass = representative.vatId,
                vatRate = formatDecimal(representative.vatRate),
                discount = toFormattedDouble(representative.discount),
                customPrice = representative.customPrice,
                takeAway = representative.takeAway,
                transferred = representative.transferred,
                sideNotes = representative.sideNotes,
                extras = representative.extras.map { it.toSelectedOptionDto() }.ifEmpty { null },
                quantity = groupedItems.size, // Number of items in this group
            )
        }

fun List<OrderItemDto.OrderItemResponseDto>.negativeItemQuantity(): List<OrderItemDto.OrderItemResponseDto> =
    this.map {
        it.copy(
            quantity = -it.quantity,
        )
    }

private fun OrderLineExtraView.toSelectedOptionDto(): OrderItemDto.SelectedOptionDto =
    OrderItemDto.SelectedOptionDto(
        optionId = optionId,
        name = name,
        priceDelta = priceDelta.toPlainString(),
        groupName = groupName,
        groupId = groupId,
        quantity = quantity,
    )

/**
 * Data class for grouping order lines by their properties (excluding ID).
 */
private data class GroupingKey(
    val productId: Long,
    val unitPrice: BigDecimal,
    val finalPrice: BigDecimal,
    val itemStatus: String,
    val vatClass: String,
    val vatRate: BigDecimal,
    val customPrice: Boolean,
    val takeAway: Boolean,
    val transferred: Boolean,
    val sideNotes: String?,
    val extras: List<String>?,
)
