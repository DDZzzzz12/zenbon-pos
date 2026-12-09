/**
 * Shop Information entity to DTO mapping functions.
 *
 * Provides conversion methods for ShopInfoRecords to their corresponding DTOs
 * for API responses and data transfer operations.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.setup.mapper

import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.features.setup.domain.models.ShopInfoRecord

/**
 * Converts ShopInfoRecord to ShopInfoResponseDto.
 */
fun ShopInfoRecord.toResponse(): ShopInfoDto.ShopInfoResponseDto =
    ShopInfoDto.ShopInfoResponseDto(
        shopId = this.shopId,
        shopName = this.shopName,
        companyName = this.companyName,
        shopAddress = this.shopAddress,
        shopCity = this.shopCity,
        zipCode = this.zipCode,
        shopCountry = this.shopCountry,
        shopPhone = this.shopPhone,
        shopTaxNumber = this.shopTaxNumber,
        ustIdNr = this.ustIdNr,
        shopBankName = this.shopBankName,
        shopBankBic = this.shopBankBic,
        shopBankIBAN = this.shopBankIBAN,
        shopEmail = this.shopEmail,
        shopTimezone = this.shopTimezone,
        shopWebsite = this.shopWebsite,
        restaurantMode = this.restaurantMode,
        kioskMode = this.kioskMode,
        logoUrl = this.logoUrl,
        createAt = this.createAt.toString(),
    )

fun ShopInfoRecord.toEmployeeShopInfoResponseDto(): ShopInfoDto.EmployeeShopInfoDto =
    ShopInfoDto.EmployeeShopInfoDto(
        shopId = this.shopId,
        shopName = this.shopName,
        shopAddress = this.shopAddress,
        shopCity = this.shopCity,
    )

/**
 * Extension function to create ShopInfoResponseDto.fromRecord() functionality.
 */
fun ShopInfoDto.ShopInfoResponseDto.Companion.fromRecord(record: ShopInfoRecord): ShopInfoDto.ShopInfoResponseDto = record.toResponse()
