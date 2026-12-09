package org.example.project.testutils.seed

import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.NewChoiceGroupOption
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.money.Decimal

// Catalog fixtures on [TestSeed] (step 5 S4c): extras, choice groups and product links through the production
// repositories, each call one write transaction.

/** A product extra (`ProductExtrasRepository.create`); [linkedProductId] is set by a row write (only provisioning sets it). */
fun TestSeed.extra(
    name: String,
    price: String = "9.0000",
    isActive: Boolean = true,
    linkedProductId: Long? = null,
): Int {
    val id = write { repository<ProductExtrasRepository>().create(ProductExtrasChange(name, null, null, Decimal.parse(price), isActive)).id }
    if (linkedProductId != null) rows.update("product_extras", mapOf("linked_product_id" to linkedProductId), mapOf("id" to id))
    return id
}

/** An active choice group (`ChoiceGroupRepository.create`) placing [options] (extra id to price delta) in list order; its id. */
fun TestSeed.choiceGroup(
    name: String,
    minSelections: Int = 0,
    maxSelections: Int = 1,
    options: List<Pair<Int, String>> = emptyList(),
): Int =
    write {
        val groups = repository<ChoiceGroupRepository>()
        val id = groups.create(ChoiceGroupChange(name, null, null, minSelections, maxSelections, isActive = true)).id
        if (options.isNotEmpty()) {
            groups.replaceOptions(id, options.mapIndexed { index, (extraId, delta) -> NewChoiceGroupOption(extraId, Decimal.parse(delta), index, false) })
        }
        id
    }

/** Links choice group [groupId] to product [productId] (`ProductChoiceGroupRepository.attachIfAbsent`). */
fun TestSeed.attachChoiceGroup(
    productId: Long,
    groupId: Int,
) = write { repository<ProductChoiceGroupRepository>().attachIfAbsent(productId, groupId) }

/** Sets product [productId]'s image URL (`ProductRepository.update`, every other field as stored). */
fun TestSeed.setProductImageUrl(
    productId: Long,
    url: String?,
) = write {
    val products = repository<ProductRepository>()
    val current = checkNotNull(products.findById(productId)) { "no product $productId" }
    products.update(
        productId,
        ProductChange(
            productNumber = current.productNumber,
            name = current.name,
            enName = current.enName,
            chName = current.chName,
            description = current.description,
            price = current.price,
            categoryId = current.categoryId,
            productType = current.productType,
            isActive = current.isActive,
            allowCustomPrice = current.allowCustomPrice,
            imageUrl = url,
            pfandTypeId = current.pfandTypeId,
        ),
    )
}
