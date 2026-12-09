package org.example.project.features.dsfinvk

import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto.BusinessCaseTypes
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkEntry
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.zBonRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("testdb")
class DsfinvkKassenbuchPerLineGvTypTest {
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

    @Test
    fun `manual cash sale with a Pfand line exports a Pfand bonpos row`() {
        val header =
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_SALE,
                        belegNr = "2026-07-0700",
                        vorzBetrag = "2.25",
                        belegDatum = "09.07.2026",
                        belegtext = "Barverkauf",
                    ),
                lineItemsData =
                    listOf(
                        KassenbuchDto.LineItemData(vorzBetrag = "2.00", ustSatz = "19", kind = KassenbuchLineKind.STANDARD),
                        KassenbuchDto.LineItemData(vorzBetrag = "0.25", ustSatz = "19", kind = KassenbuchLineKind.PFAND),
                    ),
            )
        val rows = service.generateKassenbuchLineItems(listOf(db.seed.dsfinvkEntry(header)), listOf(db.seed.zBonRecord(zBon)), "K1")
        assertEquals(BusinessCaseTypes.UMSATZ, rows[0].gvTyp)
        assertEquals(BusinessCaseTypes.PFAND, rows[1].gvTyp)
        assertEquals("Pfand", rows[1].gvName)
    }

    @Test
    fun `metro expense keeps Auszahlung for goods and Gutschein lines`() {
        val header =
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_EXPENSE,
                        belegNr = "2026-07-0701",
                        vorzBetrag = "-30.56",
                        belegDatum = "09.07.2026",
                        belegtext = "Metro",
                    ),
                lineItemsData =
                    listOf(
                        KassenbuchDto.LineItemData(vorzBetrag = "-23.78", ustSatz = "19", kind = KassenbuchLineKind.STANDARD),
                        KassenbuchDto.LineItemData(vorzBetrag = "-131.78", ustSatz = "7", kind = KassenbuchLineKind.STANDARD),
                        KassenbuchDto.LineItemData(vorzBetrag = "19.11", ustSatz = "19", kind = KassenbuchLineKind.GUTSCHEIN),
                        KassenbuchDto.LineItemData(vorzBetrag = "105.89", ustSatz = "7", kind = KassenbuchLineKind.GUTSCHEIN),
                    ),
            )
        val rows = service.generateKassenbuchLineItems(listOf(db.seed.dsfinvkEntry(header)), listOf(db.seed.zBonRecord(zBon)), "K1")
        assertEquals(4, rows.size)
        assertTrue(rows.all { it.gvTyp == BusinessCaseTypes.AUSZAHLUNG })
    }
}
