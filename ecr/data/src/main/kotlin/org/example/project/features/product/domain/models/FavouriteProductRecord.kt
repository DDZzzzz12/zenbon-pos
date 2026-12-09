package org.example.project.features.product.domain.models

import org.example.project.money.Decimal

/** One `favourite_product` slot: [productId] at [sortingPosition] (0 first), with the analytics columns the slot carries. */
data class FavouriteProductRecord(
    val id: Long,
    val productId: Long,
    val sortingPosition: Int,
    val orderCount: Long,
    val totalRevenue: Decimal,
    val lastPeriodCount: Long,
    val lastPeriodRevenue: Decimal,
    val calculatedAt: String?,
    val periodDays: Int,
)
