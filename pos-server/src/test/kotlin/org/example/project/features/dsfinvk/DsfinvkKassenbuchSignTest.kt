package org.example.project.features.dsfinvk

import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkEntry
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.zBonRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals

@Tag("testdb")
class DsfinvkKassenbuchSignTest {
    private lateinit var db: FiscalTestDb
    private var shopId = 0L
    private lateinit var employeeId: UUID
    private var zBonId = 0L

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
        shopId = db.seed.shop().shopId
        employeeId = db.seed.admin().id
        zBonId = db.fiscal.zBonFullDay(shopId, employeeId)
    }

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `mixed-sign kassenbuch lines keep their true signs in bonpos rows`() {
        // Only the two internal mapping functions are exercised — the ctor deps stay untouched.
        val service = db.seed.dsfinvkExportService(json = Json { ignoreUnknownKeys = true })
        run {
            val header =
                db.seed.kassenbuchEntry(
                    shopId = shopId,
                    employeeId = employeeId,
                    headerData =
                        KassenbuchDto.KassenbuchData(
                            entryType = KassenbuchEntryType.CASH_SALE,
                            belegNr = "2026-07-0300",
                            vorzBetrag = "80.0",
                            belegDatum = "08.07.2026",
                            belegtext = "ZBon Nr. 9",
                        ),
                    lineItemsData =
                        listOf(
                            KassenbuchDto.LineItemData(vorzBetrag = "100.0", ustSatz = "19"),
                            KassenbuchDto.LineItemData(
                                vorzBetrag = "-20.0",
                                belegtext = "TE:Unbare Zahlung: CARD",
                                kind = KassenbuchLineKind.NON_CASH_PAYMENT,
                            ),
                        ),
                )
            val rows = service.generateKassenbuchLineItems(listOf(db.seed.dsfinvkEntry(header)), listOf(db.seed.zBonRecord(zBonId)), "K1")
            assertEquals(2, rows.size)
            assertEquals("100.00", rows[0].stkBr)
            assertEquals("-20.00", rows[1].stkBr) // was "+20.00"-equivalent before the fix
        }
    }
}
