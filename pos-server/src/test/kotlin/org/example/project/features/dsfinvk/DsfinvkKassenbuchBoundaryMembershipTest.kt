package org.example.project.features.dsfinvk

import kotlinx.datetime.LocalDateTime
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
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * Round-3 INV-F8: a Kassenbuch entry stamped exactly on the boundary shared by two consecutive
 * closings must aggregate into EXACTLY ONE closing's businesscases — the old inclusive
 * `createdAt <= endTime` predicate counted it into both.
 */
@Tag("testdb")
@DisplayName("DSFinV-K Kassenbuch boundary membership (round-3 INV-F8)")
class DsfinvkKassenbuchBoundaryMembershipTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService(json = Json { ignoreUnknownKeys = true }) }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `entry on a shared closing boundary is counted once`() {
        val shop = db.seed.shop()
        val employee = db.seed.admin()

        fun closing(
            start: LocalDateTime,
            end: LocalDateTime,
            nummer: Long,
        ) = db.fiscal.zBon(
            shopId = shop.shopId,
            employeeId = employee.id,
            startTime = start,
            endTime = end,
            cancelledAmount = BigDecimal.ZERO,
            totalDiscounts = BigDecimal.ZERO,
            totalPosRevenue = BigDecimal.ZERO,
            adminTip = BigDecimal.ZERO,
            openingBalance = BigDecimal.ZERO,
            expenses = BigDecimal.ZERO,
            cashRevenue = BigDecimal.ZERO,
            closingBalance = BigDecimal.ZERO,
            createdAt = end,
            trainingRevenue = BigDecimal.ZERO,
            trainingBillCount = 0,
            refundAmount = BigDecimal.ZERO,
            stornoBillCount = 0,
            zbonNummer = nummer,
        )

        val boundary = LocalDateTime(2026, 7, 13, 12, 0)
        val z1 = closing(LocalDateTime(2026, 7, 13, 8, 0), boundary, 1L)
        val z2 = closing(boundary, LocalDateTime(2026, 7, 13, 18, 0), 2L)

        val header =
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_SALE,
                        belegNr = "2026-07-0800",
                        vorzBetrag = "2.00",
                        belegDatum = "13.07.2026",
                        belegtext = "Barverkauf",
                    ),
                lineItemsData =
                    listOf(
                        KassenbuchDto.LineItemData(vorzBetrag = "2.00", ustSatz = "19", kind = KassenbuchLineKind.STANDARD),
                    ),
            )
        // No own closing; stamped EXACTLY on the shared boundary.
        db.fiscal.update("kassenbuch_header", "id", header, arrayOf("zbon_id" to null))
        db.fiscal.update("kassenbuch_header", "id", header, arrayOf("created_at" to boundary))

        val rows = service.aggregateKassenbuchBusinessCases(listOf(db.seed.dsfinvkEntry(header)), listOf(db.seed.zBonRecord(z1), db.seed.zBonRecord(z2)), "K1")
        val closingsWithRows = rows.map { it.zNr }.toSet()
        assertEquals(
            1,
            closingsWithRows.size,
            "boundary entry must aggregate into exactly one closing; got zNrs=$closingsWithRows",
        )
    }
}
