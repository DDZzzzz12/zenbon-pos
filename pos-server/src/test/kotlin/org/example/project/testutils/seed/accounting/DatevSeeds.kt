package org.example.project.testutils.seed.accounting

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.seed.FiscalRows
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.firstShop
import java.math.BigDecimal

// What the DATEV export-log route tests seed (step 5 S4i): the export settings and one exportable Kassenbuch entry.

/**
 * Stores [config] under [key] for [shopId] (description "test", as the old raw upsert wrote it) through
 * `ConfigurationRepository.setSetting`, then refreshes the process-wide configuration cache.
 */
fun TestSeed.datevSetting(
    shopId: Long,
    key: ConfigKey,
    config: JsonObject,
) {
    setting(shopId, key, config, "test")
    runBlocking { ShopConfigurationManager.refreshConfiguration() }
}

/**
 * One exportable Kassenbuch entry of the first shop's fiscal book (header + one 19 % line of 10.00), SIGNED with no TSE
 * run behind it and created at a fixed 2026-04-15 12:00, inside the April 2026 window the tests query — a historic shape
 * no writer stores, so row writes. Booked by [employeeUsername] (the old fixture took `Employee.all().first()`).
 */
fun TestSeed.datevKassenbuchEntry(employeeUsername: String = "admin"): Long {
    val shopId = firstShop().shopId
    val fiscal = FiscalRows(rows)
    val header =
        fiscal.kassenbuchHeader(
            shopId = shopId,
            cashBookId = fiscalBook(shopId).id,
            employeeId = employeeByUsername(employeeUsername).id,
            entryType = KassenbuchEntryType.CASH_SALE,
            belegNr = "2026-04-0001",
            belegDatum = "15.04.2026",
            belegtext = "Test entry",
            totalAmount = BigDecimal("10.0000"),
            currentBalance = BigDecimal("10.0000"),
            createdAt = LocalDateTime(2026, 4, 15, 12, 0),
            waehrung = "EUR",
            tseSigningStatus = TseSigningStatus.SIGNED,
            isLocked = false,
        )
    fiscal.kassenbuchLineItem(
        headerId = header,
        lineNumber = 0,
        vorzBetrag = BigDecimal("10.00"),
        subBalance = BigDecimal("10.0000"),
        ustSatz = "19",
    )
    return header
}
