package org.example.project.features.setup.domain.models

import kotlinx.datetime.LocalDateTime

/** A `shop_info` row as plain data: what [org.example.project.features.setup.domain.repository.ShopInfoRepository] returns. */
data class ShopInfoRecord(
    val shopId: Long,
    val shopName: String,
    val companyName: String?,
    val shopAddress: String,
    val shopCity: String,
    val zipCode: Int,
    val ustIdNr: String?,
    val shopCountry: String,
    val shopPhone: String,
    val shopTaxNumber: String?,
    val shopBankName: String?,
    val shopBankBic: String?,
    val shopBankIBAN: String?,
    val shopEmail: String?,
    val shopTimezone: String,
    val shopWebsite: String?,
    val restaurantMode: Boolean,
    val kioskMode: Boolean,
    val logoUrl: String?,
    val createAt: LocalDateTime,
)
