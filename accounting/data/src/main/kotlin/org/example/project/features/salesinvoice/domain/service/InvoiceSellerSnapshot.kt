package org.example.project.features.salesinvoice.domain.service

import org.example.project.features.setup.domain.models.ShopInfoRecord

/**
 * The seller block an invoice snapshots from `shop_info` at creation — the company name when set, else the shop
 * name. Snapshotted rather than referenced: `shop_info` is editable and an issued invoice is not.
 */
fun ShopInfoRecord.toInvoiceSeller(): InvoiceSeller =
    InvoiceSeller(
        name = companyName?.takeIf { it.isNotBlank() } ?: shopName,
        vatId = ustIdNr,
        taxNumber = shopTaxNumber,
        street = shopAddress,
        zip = zipCode.toString(),
        city = shopCity,
        country = shopCountry,
    )
