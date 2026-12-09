package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.ecr.db.ProductCategoryRepositoryImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.product.data.repository.ChoiceGroupRepositoryImpl
import org.example.project.features.product.data.repository.ProductChoiceGroupRepositoryImpl
import org.example.project.features.product.data.repository.ProductExtrasRepositoryImpl
import org.example.project.features.product.data.repository.ProductRepositoryImpl
import org.example.project.features.voucher.data.service.VoucherProvisioning

/** The real product-extras repository over the engine, as the server wires it. */
fun testProductExtrasRepository(): ProductExtrasRepositoryImpl = ProductExtrasRepositoryImpl(DatabaseFactory.engine())

/** The real choice-group repository over the engine, as the server wires it. */
fun testChoiceGroupRepository(): ChoiceGroupRepositoryImpl = ChoiceGroupRepositoryImpl(DatabaseFactory.engine())

/** The real product repository over the engine, as the server wires it. */
fun testProductRepository(): ProductRepositoryImpl = ProductRepositoryImpl(DatabaseFactory.engine())

/** The real product-choice-group repository over the engine, as the server wires it. */
fun testProductChoiceGroupRepository(): ProductChoiceGroupRepositoryImpl = ProductChoiceGroupRepositoryImpl(DatabaseFactory.engine())

/** The real product-category repository over the engine, as the server wires it. */
fun testProductCategoryRepository(): ProductCategoryRepositoryImpl = ProductCategoryRepositoryImpl(DatabaseFactory.engine())

/** The real voucher provisioning over the engine repositories, as the server wires it. */
fun testVoucherProvisioning(): VoucherProvisioning =
    VoucherProvisioning(
        testProductCategoryRepository(),
        testProductRepository(),
        testPaymentTypeRepository(),
        testRTableRepository(),
        AuditWriteRepositoryImpl(DatabaseFactory.engine()),
    )
