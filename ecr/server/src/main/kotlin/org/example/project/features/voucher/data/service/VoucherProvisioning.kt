package org.example.project.features.voucher.data.service

import org.example.project.catalog.ProductCategoryChange
import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRecord
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.core.utils.SystemRecords
import org.example.project.features.audit.domain.models.NewEntryLog
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.repository.ConfigurationContributor
import org.example.project.features.table.domain.models.RTableValues
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.money.Decimal
import org.example.project.utils.config.VoucherConfigUtil
import org.slf4j.LoggerFactory

/**
 * Provisions the voucher records (category, product, GUTSCHEIN payment type, VOUCHER virtual table)
 * the platform configuration repository used to create itself. Runs in the caller's transaction.
 */
class VoucherProvisioning(
    private val categories: ProductCategoryRepository,
    private val products: ProductRepository,
    private val paymentTypes: PaymentTypeRepository,
    private val tables: RTableRepository,
    private val audit: AuditWriteRepository,
) : ConfigurationContributor {
    private val logger = LoggerFactory.getLogger(VoucherProvisioning::class.java)

    override fun onSettingWritten(
        key: ConfigKey,
        raw: String,
    ) {
        if (key == ConfigKey.VOUCHER_CONFIG) checkVoucherConfig(raw)
    }

    override fun afterDefaultsInitialized(shopId: Long) {
        // Ensure the VOUCHER virtual table exists — the counter voucher sale opens its session on it
        ensureVoucherTable()
    }

    /**
     * Ensures the VOUCHER virtual table exists.
     *
     * Creates a system table on the VOUCHER location type if one does not already exist.
     * The counter voucher sale (`VoucherServiceImpl.createCounterVoucher`) opens its session
     * on this table, so it has to exist before a voucher can be sold without a table session.
     * Idempotent — safe to call repeatedly.
     *
     * This used to provision a QUICK_SALE table instead. That flow was removed in 314bf97f9 and
     * nothing can open a session on such a table any more, while the VOUCHER table it left behind
     * was only created as a side effect of saving voucher settings through [setSetting] — never
     * during [initializeDefaults], which seeds VOUCHER_CONFIG by inserting straight into
     * ShopConfigurationTable. The QUICK_SALE location type itself is deliberately retained so
     * historical quick-sale bills stay resolvable.
     */
    private fun ensureVoucherTable() {
        val table = tables.firstByLocationType(WellKnownLocationTypes.VOUCHER)
        if (table != null) {
            // A table provisioned before V131 on a database the migration did not reach.
            if (!table.isSystem) tables.markSystem(table.id)
        } else {
            // The insert's foreign key refuses a database without the VOUCHER location type.
            tables
                .create(
                    RTableValues(
                        tableNumber = SystemRecords.VOUCHER_TABLE_NUMBER,
                        seats = null,
                        locationTypeId = WellKnownLocationTypes.VOUCHER,
                        tableStatus = TableStatus.FREE,
                        positionX = null,
                        positionY = null,
                        rotation = null,
                        width = null,
                        height = null,
                        assignmentPriority = 0,
                    ),
                    isSystem = true,
                ).also {
                    logger.info("Created VOUCHER virtual table with ID: ${it.id}")
                }
        }
    }

    /**
     * Checks and creates voucher configuration if needed.
     *
     * Ensures that when internal voucher system is enabled, the necessary
     * product category and product entries exist in the database.
     *
     * @param voucherConfig JSON string containing voucher configuration
     */
    private fun checkVoucherConfig(voucherConfig: String) {
        val config = VoucherConfigUtil.parseVoucherConfig(voucherConfig)

        if (config.enabled && config.sources.firstOrNull { it.type == VoucherSourceType.INTERNAL }?.enabled == true) {
            enableVoucherRecords()
        } else {
            disableVoucherRecords()
        }
    }

    /** Finds, reactivates or creates the VOUCHER category, VOU product, VOUCHER table and GUTSCHEIN payment type. */
    private fun enableVoucherRecords() {
        val category = ensureActiveCategory()
        ensureActiveProduct(category.id)
        ensureVoucherTable()
        ensureActivePaymentType()
    }

    private fun ensureActiveCategory(): ProductCategoryRecord {
        val existing = categories.byName(VOUCHER_CATEGORY_NAME)
        if (existing == null) {
            return categories
                .create(
                    ProductCategoryDraft(
                        id = null,
                        name = VOUCHER_CATEGORY_NAME,
                        enName = "Voucher",
                        chName = "优惠券",
                        description = "Gift vouchers and prepaid certificates",
                        isActive = true,
                        // Place at end of category list (max value for NUMERIC(8,5))
                        sortPosition = Decimal.parse("999.99"),
                        visibility = "EVERYWHERE",
                    ),
                ).also {
                    logger.info("Created VOUCHER category with ID: {}", it.id)
                    logChange(ChangeEntityType.CATEGORY, LogOperation.CREATE, it.id.toString(), VOUCHER_CATEGORY_NAME)
                }
        }
        if (existing.isActive) return existing
        return checkNotNull(categories.update(existing.id, existing.asChange(isActive = true))) { "VOUCHER category ${existing.id} vanished" }
            .also {
                logger.info("Reactivated VOUCHER category with ID: {}", it.id)
                logChange(ChangeEntityType.CATEGORY, LogOperation.UPDATE, it.id.toString(), VOUCHER_CATEGORY_NAME)
            }
    }

    private fun ensureActiveProduct(categoryId: Int) {
        val existing = findVoucherProduct(categoryId)
        if (existing == null) {
            val created =
                products.create(
                    ProductChange(
                        productNumber = VOUCHER_PRODUCT_NUMBER,
                        name = "Voucher",
                        enName = "Voucher",
                        chName = "优惠券",
                        description = "Gift voucher for flexible value redemption",
                        // Voucher value is dynamic
                        price = Decimal.ZERO,
                        categoryId = categoryId,
                        productType = ProductType.VOUCHER,
                        isActive = true,
                        allowCustomPrice = false,
                        imageUrl = null,
                        pfandTypeId = null,
                    ),
                )
            logger.info("Created VOUCHER product with ID: {}", created.id)
            logChange(ChangeEntityType.PRODUCT, LogOperation.CREATE, created.id.toString(), VOUCHER_PRODUCT_NUMBER)
            return
        }
        if (existing.isActive) return
        products.update(existing.id, existing.asChange().copy(isActive = true))
        logger.info("Reactivated VOUCHER product with ID: {}", existing.id)
        logChange(ChangeEntityType.PRODUCT, LogOperation.UPDATE, existing.id.toString(), VOUCHER_PRODUCT_NUMBER)
    }

    private fun ensureActivePaymentType() {
        val existing = paymentTypes.findByName(VOUCHER_PAYMENT_TYPE_NAME)
        if (existing == null) {
            val created =
                paymentTypes.createPaymentType(
                    name = VOUCHER_PAYMENT_TYPE_NAME,
                    en = "Voucher",
                    ch = "代金券",
                    isCash = false,
                    isActive = true,
                    isVoucher = true,
                )
            logger.info("Created GUTSCHEIN payment type")
            logChange(ChangeEntityType.PAYMENT_TYPE, LogOperation.CREATE, created.id.toString(), VOUCHER_PAYMENT_TYPE_NAME)
            return
        }
        if (existing.isActive && existing.isVoucher) return
        paymentTypes.updatePaymentType(existing.id, isActive = true, isVoucher = true)
        logger.info("Reactivated GUTSCHEIN payment type")
        logChange(ChangeEntityType.PAYMENT_TYPE, LogOperation.UPDATE, existing.id.toString(), VOUCHER_PAYMENT_TYPE_NAME)
    }

    /** Deactivates the VOU product, the VOUCHER category and the GUTSCHEIN payment type, when they exist. */
    private fun disableVoucherRecords() {
        categories.byName(VOUCHER_CATEGORY_NAME)?.let { category ->
            findVoucherProduct(category.id)?.let { product ->
                products.deactivate(product.id)
                logger.info("Deactivated VOUCHER product (ID: {}) as internal voucher source is disabled", product.id)
                logChange(ChangeEntityType.PRODUCT, LogOperation.UPDATE, product.id.toString(), VOUCHER_PRODUCT_NUMBER)
            }
            categories.delete(category.id)
            logger.info("Deactivated VOUCHER category (ID: {}) as internal voucher source is disabled", category.id)
            logChange(ChangeEntityType.CATEGORY, LogOperation.DELETE, category.id.toString(), VOUCHER_CATEGORY_NAME)
        }

        paymentTypes.findByName(VOUCHER_PAYMENT_TYPE_NAME)?.let { paymentType ->
            paymentTypes.updatePaymentType(paymentType.id, isActive = false)
            logger.info("Deactivated GUTSCHEIN payment type")
            logChange(ChangeEntityType.PAYMENT_TYPE, LogOperation.UPDATE, paymentType.id.toString(), VOUCHER_PAYMENT_TYPE_NAME)
        }
    }

    /**
     * Writes the change-feed row the till's sync reads, in the caller's transaction. These records are written
     * here, not through the catalog and payment-type services, so without this row a client learns the
     * GUTSCHEIN tender only at its next login sync. The data-change notification is sent after commit by the
     * service that saved the setting.
     */
    private fun logChange(
        type: ChangeEntityType,
        operation: LogOperation,
        entityId: String,
        name: String,
    ) {
        audit.insertEntryLog(NewEntryLog(type, operation, entityId, name, "Voucher feature provisioning: $name", null))
    }

    private fun findVoucherProduct(categoryId: Int): ProductRecord? =
        products
            .findByNumber(VOUCHER_PRODUCT_NUMBER)
            ?.takeIf { it.categoryId == categoryId && it.productType == ProductType.VOUCHER }

    private fun ProductCategoryRecord.asChange(isActive: Boolean) =
        ProductCategoryChange(
            name = name,
            enName = enName,
            chName = chName,
            description = description,
            isActive = isActive,
            sortPosition = sortPosition,
            visibility = visibility,
        )

    private fun ProductRecord.asChange() =
        ProductChange(
            productNumber = productNumber,
            name = name,
            enName = enName,
            chName = chName,
            description = description,
            price = price,
            categoryId = categoryId,
            productType = productType,
            isActive = isActive,
            allowCustomPrice = allowCustomPrice,
            imageUrl = imageUrl,
            pfandTypeId = pfandTypeId,
        )

    private companion object {
        const val VOUCHER_CATEGORY_NAME = "VOUCHER"
        const val VOUCHER_PRODUCT_NUMBER = "VOU"
        const val VOUCHER_PAYMENT_TYPE_NAME = "GUTSCHEIN"
    }
}
