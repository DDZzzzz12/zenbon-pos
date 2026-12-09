package org.example.project.features.pfand.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.pfand.domain.models.PfandTypeRecord
import org.example.project.features.pfand.domain.repository.PfandBackingProductRepository
import org.example.project.features.product.domain.models.SystemCategoryNames
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [PfandBackingProductRepository] on any [DatabaseEngine]: `Product.sq` for the products, the pilot
 * [ProductCategoryRepository] for the `PFAND` category. Never opens a transaction; the calling service owns
 * it, so the category and the products are written in the same one.
 *
 * A type's backing product is the lowest-id row that carries the matching flag.
 */
class PfandBackingProductRepositoryImpl(
    private val engine: DatabaseEngine,
    private val categories: ProductCategoryRepository,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : PfandBackingProductRepository {
    private val queries = EcrDatabases.create(engine.driver).productQueries

    override fun seed(type: PfandTypeRecord) {
        val categoryId = pfandCategoryId().toLong()
        insert(type, "PFAND-${type.id}", depositName(type), categoryId, isDeposit = true)
        // The price is a positive magnitude; the refund sign is applied on the order line (spec §6).
        insert(type, "LEERGUT-${type.id}", returnName(type), categoryId, isDeposit = false)
    }

    override fun sync(type: PfandTypeRecord) {
        queries
            .selectDepositBackingId(type.id)
            .executeAsOne()
            .MIN
            ?.let { update(it, type, depositName(type)) }
        queries
            .selectReturnBackingId(type.id)
            .executeAsOne()
            .MIN
            ?.let { update(it, type, returnName(type)) }
    }

    override fun deactivate(pfandTypeId: Long) {
        val stamp = now()
        queries
            .selectDepositBackingId(pfandTypeId)
            .executeAsOne()
            .MIN
            ?.let { queries.deactivateBacking(stamp, it) }
        queries
            .selectReturnBackingId(pfandTypeId)
            .executeAsOne()
            .MIN
            ?.let { queries.deactivateBacking(stamp, it) }
    }

    private fun insert(
        type: PfandTypeRecord,
        productNumber: String,
        name: String,
        categoryId: Long,
        isDeposit: Boolean,
    ) = queries.insertBacking(
        productNumber = productNumber,
        name = name,
        price = type.depositValue,
        categoryId = categoryId,
        updatedAt = now(),
        isDeposit = isDeposit,
        isDepositReturn = !isDeposit,
        pfandTypeId = type.id,
    )

    private fun update(
        id: Long,
        type: PfandTypeRecord,
        name: String,
    ) = queries.updateBacking(price = type.depositValue, name = name, isActive = type.isActive, updatedAt = now(), id = id)

    private fun pfandCategoryId(): Int = (categories.byName(SystemCategoryNames.PFAND) ?: categories.create(PFAND_CATEGORY)).id

    private fun depositName(type: PfandTypeRecord) = "${type.name} Pfand"

    private fun returnName(type: PfandTypeRecord) = "${type.name} Rückgabe"

    private companion object {
        val PFAND_CATEGORY =
            ProductCategoryDraft(
                id = null,
                name = SystemCategoryNames.PFAND,
                enName = "Deposit",
                chName = "押金",
                description = "System deposit (Pfand) articles",
                isActive = true,
                sortPosition = Decimal.parse("999.98"),
                visibility = "EVERYWHERE",
            )
    }
}
