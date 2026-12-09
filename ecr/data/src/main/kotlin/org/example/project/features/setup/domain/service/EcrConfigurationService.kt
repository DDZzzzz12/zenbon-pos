package org.example.project.features.setup.domain.service

import kotlinx.serialization.json.JsonElement

/**
 * Shop-configuration reads and writes behind the ecr configuration routes (VAT mapping, voucher
 * configuration, print settings, order rules, billing rules).
 *
 * Every function is one transaction over the matching configuration key. Each `save*` refreshes the
 * configuration cache after that transaction has committed; [saveOrderRules] then also publishes the
 * round-robin "next" update, in that order (commit, refresh, publish). Reads return the stored value
 * as is: defaulting stays with the caller.
 */
interface EcrConfigurationService {
    suspend fun vatMappingJson(shopId: Long): String

    suspend fun saveVatMapping(
        shopId: Long,
        json: String,
    )

    suspend fun voucherConfig(shopId: Long): JsonElement?

    suspend fun saveVoucherConfig(
        shopId: Long,
        value: JsonElement,
    )

    suspend fun printSettings(shopId: Long): JsonElement?

    suspend fun savePrintSettings(
        shopId: Long,
        value: JsonElement,
    )

    suspend fun orderRules(shopId: Long): JsonElement?

    suspend fun saveOrderRules(
        shopId: Long,
        value: JsonElement,
    )

    suspend fun billingRules(shopId: Long): JsonElement?

    suspend fun saveBillingRules(
        shopId: Long,
        value: JsonElement,
    )
}
