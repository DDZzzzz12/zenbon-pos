package org.example.project.features.dsfinvk

import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkEntries
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.zBonRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("testdb")
class DsfinvkNonFiscalExclusionTest {
    private lateinit var db: FiscalTestDb
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private var zBon = 0L

    private val service by lazy { db.seed.dsfinvkExportService(json = Json { ignoreUnknownKeys = true }) }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
        shop = db.seed.shop()
        employee = db.seed.admin()
        zBon = db.fiscal.zBonFullDay(shop.shopId, employee.id)
    }

    @AfterEach
    fun teardown() = db.close()

    private fun entry(
        beleg: String,
        cashBookId: Long,
    ): Long =
        db.seed.kassenbuchEntry(
            shopId = shop.shopId,
            employeeId = employee.id,
            headerData =
                KassenbuchDto.KassenbuchData(
                    entryType = KassenbuchEntryType.CASH_SALE,
                    belegNr = beleg,
                    vorzBetrag = "100.0",
                    belegDatum = "09.07.2026",
                    belegtext = "x",
                    cashBookId = cashBookId,
                ),
            lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "100.0", ustSatz = "19")),
        )

    @Test
    fun `the exportable filter drops the Tresor row while keeping the Ladenkasse row`() {
        val kasse = db.seed.fiscalBook(shop.shopId).id
        val tresor = db.seed.cashBook(shop.shopId, "Tresor", isFiscal = false, datevAccount = "1010").id

        val fiscal = entry("2026-07-0601", kasse)
        val safe = entry("2026-07-9601", tresor)
        val all = db.seed.dsfinvkEntries(listOf(fiscal, safe))

        // Exactly the filter generateExport applies to all five consumers.
        // Calls the PRODUCTION predicate, not a copy of it. An inlined
        // `all.filter { !it.isZbonAggregate && it.cashBook.isFiscal }` here would pass even
        // if the rule were deleted from generateExport — a guard that guards nothing on a
        // tax-office filing.
        val exportable = service.filterExportableKassenbuchEntries(all)

        val fiscalBonId = "KB-$fiscal"
        val safeBonId = "KB-$safe"

        val lineRows = service.generateKassenbuchLineItems(exportable, listOf(db.seed.zBonRecord(zBon)), "K1")
        assertFalse(
            lineRows.any { it.bonId == safeBonId },
            "a safe is not an elektronisches Aufzeichnungssystem — nothing in it belongs in DSFinV-K",
        )
        assertTrue(lineRows.any { it.bonId == fiscalBonId }, "the Ladenkasse entry is retained")

        // Sanity: without the filter the Tresor row WOULD appear — proves the filter matters.
        val unfiltered = service.generateKassenbuchLineItems(all, listOf(db.seed.zBonRecord(zBon)), "K1")
        assertTrue(unfiltered.any { it.bonId == safeBonId })
    }
}
