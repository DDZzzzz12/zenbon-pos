package org.example.project.testutils.seed.services

import org.example.project.core.domain.enums.product.ProductType
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope

/**
 * Inserts a FOOD product at 1.0000 through the production [ProductRepository] in the CALLER's open transaction (call
 * it inside `engine.transactor.run`), for the audit tests that need a mutation to commit or roll back with the
 * entry-log row; the TestDb twin of their old `Product.new { }` (step 5 S4l). Returns the product id.
 */
fun TestDbScope.insertProductInTransaction(
    categoryId: Int,
    productNumber: String,
    name: String,
): Long =
    seed
        .repository<ProductRepository>()
        .create(
            ProductChange(
                productNumber = productNumber,
                name = name,
                enName = null,
                chName = null,
                description = null,
                price = Decimal.parse("1.0000"),
                categoryId = categoryId,
                productType = ProductType.FOOD,
                isActive = true,
                allowCustomPrice = false,
                imageUrl = null,
                pfandTypeId = null,
            ),
        ).id

/** Products with [productNumber] (0 or 1). */
fun TestDbScope.productCount(productNumber: String): Long = sql.long("SELECT COUNT(*) FROM product WHERE product_number = ?", productNumber)
