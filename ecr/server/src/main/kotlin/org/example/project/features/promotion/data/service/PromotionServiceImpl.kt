package org.example.project.features.promotion.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.promotion.domain.models.PromotionChange
import org.example.project.features.promotion.domain.models.PromotionRecord
import org.example.project.features.promotion.domain.repository.PromotionRepository
import org.example.project.features.promotion.domain.service.PromotionService
import org.example.project.features.promotion.mapper.toResponseDto
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.formatter.toBigDecimal
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.util.UUID

/**
 * Implementation of PromotionService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Each read runs in one [Transactor] transaction and each write in one
 * write transaction with its validation inside, so a refused request leaves nothing behind. Promotions
 * write no audit row and send no notification.
 */
class PromotionServiceImpl(
    private val repository: PromotionRepository,
    private val products: ProductRepository,
    private val employees: EmployeeRepository,
    private val tx: Transactor,
) : PromotionService {
    private val logger = LoggerFactory.getLogger(PromotionServiceImpl::class.java)

    override suspend fun getActivePromotions(): List<PromotionDto.PromotionResponseDto> = tx.run { repository.active().toResponses() }

    override suspend fun getAllPromotions(): List<PromotionDto.PromotionResponseDto> = tx.run { repository.list().toResponses() }

    override suspend fun getPromotionById(id: Long): PromotionDto.PromotionResponseDto =
        tx.run {
            val promotion = repository.findById(id) ?: throw promotionNotFound(id)
            listOf(promotion).toResponses().single()
        }

    override suspend fun createPromotion(
        employeeId: String,
        request: PromotionDto.CreatePromotionRequestDto,
    ): PromotionDto.PromotionResponseDto =
        tx.run(write = true) {
            // Structural rules first: a promotion that cannot be applied must never reach the till,
            // where the failure would surface to a cashier mid-checkout instead of to the manager
            // who configured it.
            request.validate().let { errors ->
                if (errors.isNotEmpty()) throw validationFailed(errors.joinToString("; "))
            }
            requireDiscountFitsTargetProduct(request)

            // Round-3 INV-F3: a PERCENTAGE discount above 100 % lets bill.promotionAmount exceed
            // bill.billAmount, which the billing cap then clamps — leaving the BillPromotion audit
            // rows (and the DSFinV-K Rabatt lines) inconsistent with the capped header. Reject at
            // the source. (UpdatePromotionRequestDto carries no discountType/discountValue, so the
            // discount is immutable after create — validating here is sufficient server-side.)
            if (request.discountType == DiscountType.PERCENTAGE.name) {
                val pct =
                    request.discountValue.toBigDecimalOrNull()
                        ?: throw percentageOutOfRange("percentage discount value is not a number: ${request.discountValue}")
                if (pct < BigDecimal.ZERO || pct > BigDecimal(100)) {
                    throw percentageOutOfRange("percentage discount must be between 0 and 100, was $pct")
                }
            }

            try {
                val creator = UUID.fromString(employeeId)
                val creatorNumber = employeeNumberOf(creator, employeeId)
                val change = changeFrom(request)
                val promotion = repository.create(change, creator)
                logger.info("createPromotion: created id={}, name={}", promotion.id, promotion.name)
                promotion.toResponseDto(creatorNumber)
            } catch (e: IllegalArgumentException) {
                throw validationFailed(e.message ?: "Invalid promotion request")
            } catch (e: NoSuchElementException) {
                throw PosException(
                    PosErrorCode.RESOURCE_NOT_FOUND,
                    HttpStatusCode.NotFound,
                    e.message ?: "Referenced resource not found",
                )
            }
        }

    override suspend fun updatePromotion(
        id: Long,
        request: PromotionDto.UpdatePromotionRequestDto,
    ): PromotionDto.PromotionResponseDto =
        tx.run(write = true) {
            request.validate().let { errors ->
                if (errors.isNotEmpty()) throw validationFailed(errors.joinToString("; "))
            }
            // An update may move only one end of the window, so the pure DTO check cannot see the
            // other end: compare the requested change against what is stored.
            val stored = repository.findById(id) ?: throw promotionNotFound(id)
            PromotionDto
                .validityWindowErrors(
                    validFrom = request.validFrom ?: stored.validFrom.toString(),
                    validUntil = request.validUntil ?: stored.validUntil?.toString(),
                ).let { errors ->
                    if (errors.isNotEmpty()) throw validationFailed(errors.joinToString("; "))
                }

            val promotion = repository.update(id, mergedChange(stored, request)) ?: throw promotionNotFound(id)
            logger.info("updatePromotion: updated id={}, name={}", id, promotion.name)
            listOf(promotion).toResponses().single()
        }

    override suspend fun deactivatePromotion(id: Long) {
        tx.run(write = true) {
            val promotion = repository.findById(id) ?: throw promotionNotFound(id)
            repository.deactivate(id)
            logger.info("deactivatePromotion: deactivated id={}, name={}", id, promotion.name)
        }
    }

    override suspend fun getPromotionUsage(id: Long): PromotionDto.PromotionUsageDto =
        tx.run {
            repository.findById(id) ?: throw promotionNotFound(id)
            val usage = repository.usage(id)
            PromotionDto.PromotionUsageDto(
                promotionId = id,
                timesUsed = usage.timesUsed,
                totalDiscountGiven = formatDecimal(usage.totalDeducted.toBigDecimal()),
            )
        }

    /** The creator's employee number, or the 404 a request naming a missing employee has always got. */
    private fun employeeNumberOf(
        creator: UUID,
        employeeId: String,
    ): String = employees.getEmployeeById(creator)?.employeeNumber ?: throw NoSuchElementException("Employee not found: $employeeId")

    /**
     * The row a create request describes. Parses in the order the request has always been checked:
     * discount type, value, scope, target product, dates. The value keeps the two decimals it has
     * always been stored with.
     */
    private fun changeFrom(request: PromotionDto.CreatePromotionRequestDto): PromotionChange {
        val discountType = DiscountType.valueOf(request.discountType)
        val discountValue = toBigDecimal(request.discountValue).toDecimal()
        val scope = PromotionScope.valueOf(request.scope)
        request.targetProductId?.let { products.findById(it) ?: throw NoSuchElementException("Product not found: $it") }
        return PromotionChange(
            name = request.name,
            description = request.description,
            discountType = discountType,
            discountValue = discountValue,
            scope = scope,
            targetProductId = request.targetProductId,
            isMultiUse = request.isMultiUse,
            combinable = request.combinable,
            validFrom = LocalDateTime.parse(request.validFrom),
            validUntil = request.validUntil?.let { LocalDateTime.parse(it) },
            isActive = true,
        )
    }

    /** The stored promotion with the fields the update request names replaced. */
    private fun mergedChange(
        stored: PromotionRecord,
        request: PromotionDto.UpdatePromotionRequestDto,
    ) = PromotionChange(
        name = request.name ?: stored.name,
        description = request.description ?: stored.description,
        discountType = stored.discountType,
        discountValue = stored.discountValue,
        scope = stored.scope,
        targetProductId = stored.targetProductId,
        isMultiUse = request.isMultiUse ?: stored.isMultiUse,
        combinable = request.combinable ?: stored.combinable,
        validFrom = request.validFrom?.let { LocalDateTime.parse(it) } ?: stored.validFrom,
        validUntil = request.validUntil?.let { LocalDateTime.parse(it) } ?: stored.validUntil,
        isActive = request.isActive ?: stored.isActive,
    )

    /** One employee-number lookup for the whole list. */
    private fun List<PromotionRecord>.toResponses(): List<PromotionDto.PromotionResponseDto> {
        if (isEmpty()) return emptyList()
        val numbers = employees.employeeNumbersByIds(map { it.createdBy }.distinct())
        return map { it.toResponseDto(numbers.getValue(it.createdBy)) }
    }

    /**
     * A FIXED_AMOUNT discount larger than the product it targets can never do what the manager
     * intended: `BillServiceImpl` clamps it to the item's price, so the item merely becomes free.
     *
     * This check does NOT replace that clamp. The catalog price can be lowered after the promotion
     * is created, and an `allowCustomPrice` item can be sold below catalog, so the clamp remains the
     * only thing standing between a mispriced promotion and a negative line item - which would
     * corrupt the VAT bucket, the Z-Bon totals and the DSFinV-K export.
     */
    private fun requireDiscountFitsTargetProduct(request: PromotionDto.CreatePromotionRequestDto) {
        if (request.discountType != DiscountType.FIXED_AMOUNT.name) return
        if (request.scope != PromotionScope.ITEM_SPECIFIC.name) return
        val targetProductId = request.targetProductId ?: return
        val discount = request.discountValue.toBigDecimalOrNull() ?: return
        val product = products.findById(targetProductId) ?: return
        val price = product.price.toBigDecimal()
        if (discount > price) {
            throw validationFailed(
                "discountValue $discount exceeds the price of the target product " +
                    "'${product.name}' ($price) - the discount could never be applied in full",
            )
        }
    }

    private fun promotionNotFound(id: Long) =
        PosException(
            PosErrorCode.RESOURCE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Promotion $id not found",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )

    private fun percentageOutOfRange(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.UnprocessableEntity,
            msg,
        )
}
