package org.example.project.features.setup.data.service

import kotlinx.serialization.json.JsonElement
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.service.EcrConfigurationService

/**
 * [EcrConfigurationService] over [ConfigurationRepository]: one [Transactor] transaction per call, the
 * configuration cache refreshed (and, for the order rules, the round-robin update published through
 * [publishRotation]) only after the transaction has returned.
 */
class EcrConfigurationServiceImpl(
    private val configRepository: ConfigurationRepository,
    private val tx: Transactor,
    private val configManager: IShopConfigurationManager,
    private val publishRotation: suspend () -> Unit,
) : EcrConfigurationService {
    override suspend fun vatMappingJson(shopId: Long): String = tx.run { configRepository.getStringSetting(shopId, ConfigKey.VAT_MAPPING) }

    override suspend fun saveVatMapping(
        shopId: Long,
        json: String,
    ) {
        save(shopId, ConfigKey.VAT_MAPPING, json, "VAT mapping configuration: Maps ProductType to VAT class based on conditions")
    }

    override suspend fun voucherConfig(shopId: Long): JsonElement? = read(shopId, ConfigKey.VOUCHER_CONFIG)

    override suspend fun saveVoucherConfig(
        shopId: Long,
        value: JsonElement,
    ) {
        save(shopId, ConfigKey.VOUCHER_CONFIG, value, "Voucher system configuration: Defines supported voucher sources and validation rules")
        // Toggling the feature (de)activates the VOUCHER category, the VOU product and the GUTSCHEIN tender
        // inside the save. Hints go out only now, after commit, so a till refreshes without a re-login.
        VOUCHER_PROVISIONED_TYPES.forEach { NotificationService.notifyDataChange(it, DataChangeOperation.UPDATED) }
    }

    override suspend fun printSettings(shopId: Long): JsonElement? = read(shopId, ConfigKey.PRINT_SETTINGS)

    override suspend fun savePrintSettings(
        shopId: Long,
        value: JsonElement,
    ) {
        save(shopId, ConfigKey.PRINT_SETTINGS, value, "Printer configuration enabled")
    }

    override suspend fun orderRules(shopId: Long): JsonElement? = read(shopId, ConfigKey.ORDER_RULES)

    override suspend fun saveOrderRules(
        shopId: Long,
        value: JsonElement,
    ) {
        save(shopId, ConfigKey.ORDER_RULES, value, "Order processing rules configuration")
        // The round-robin toggle decides whether there is a "next" at all. Published only now: the save has
        // committed and the config cache is refreshed, so peekNext sees the new rule.
        publishRotation()
    }

    override suspend fun billingRules(shopId: Long): JsonElement? = read(shopId, ConfigKey.BILLING_RULES)

    override suspend fun saveBillingRules(
        shopId: Long,
        value: JsonElement,
    ) {
        save(shopId, ConfigKey.BILLING_RULES, value, "Billing rules configuration")
    }

    private suspend fun read(
        shopId: Long,
        key: ConfigKey,
    ): JsonElement? = tx.run { configRepository.getSetting(shopId, key.key) }

    private suspend fun save(
        shopId: Long,
        key: ConfigKey,
        value: Any,
        description: String,
    ) {
        tx.run(write = true) {
            configRepository.setSetting(shopId = shopId, configKey = key, value = value, description = description)
        }
        configManager.refreshConfiguration()
    }

    private companion object {
        val VOUCHER_PROVISIONED_TYPES = listOf(ChangeEntityType.PAYMENT_TYPE, ChangeEntityType.PRODUCT, ChangeEntityType.CATEGORY)
    }
}
