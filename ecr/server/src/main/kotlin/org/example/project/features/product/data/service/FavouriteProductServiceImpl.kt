package org.example.project.features.product.data.service

import org.example.project.core.domain.dto.product.FavouriteProductDto
import org.example.project.db.Transactor
import org.example.project.features.product.domain.models.FavouriteProductRecord
import org.example.project.features.product.domain.repository.FavouriteProductRepository
import org.example.project.features.product.domain.service.FavouriteProductService
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal
import org.slf4j.LoggerFactory

/**
 * Implementation of favorite product analytics service.
 *
 * Throws PosException on errors; the global StatusPages handler converts to application/problem+json.
 * Each call is one [Transactor] transaction. [updateFavourites]'s only caller is the Z-Bon closing's post-commit
 * step: it runs in its own transaction after the closing has committed, without `CASH_LEDGER`.
 */
class FavouriteProductServiceImpl(
    private val favouriteProductRepository: FavouriteProductRepository,
    private val tx: Transactor,
) : FavouriteProductService {
    private val logger = LoggerFactory.getLogger(FavouriteProductServiceImpl::class.java)

    override suspend fun updateFavourites(
        limit: Int,
        periodDays: Int,
    ) {
        logger.info("updateFavourites: recalculating favourites with limit={}, periodDays={}", limit, periodDays)
        tx.run(write = true) {
            favouriteProductRepository.replaceSlots(favouriteProductRepository.topOrderedProductIds(limit), limit)
        }
        logger.info("updateFavourites: favourites recalculated successfully")
    }

    override suspend fun getFavouritesWithAnalytics(periodDays: Int): FavouriteProductDto.FavouriteProductListResponseDto {
        val products = tx.run { favouriteProductRepository.list().map { it.toAnalyticsDto() } }
        return FavouriteProductDto.FavouriteProductListResponseDto(
            products = products,
            periodDays = periodDays,
            calculatedAt = products.firstOrNull()?.calculatedAt,
        )
    }

    private fun FavouriteProductRecord.toAnalyticsDto() =
        FavouriteProductDto.FavouriteProductAnalyticsDto(
            productId = productId,
            productName = "Product $productId",
            orderCount = orderCount,
            totalRevenue = totalRevenue.toBigDecimal().toDecimalString(),
            trend = FavouriteProductDto.Trend.FLAT,
            trendPercentage = 0.0,
            periodDays = this.periodDays,
            calculatedAt = calculatedAt,
        )
}
