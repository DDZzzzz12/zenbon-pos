package org.example.project.features.zBon

import kotlinx.datetime.LocalDateTime
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.zBon.domain.models.EmployeeZBonPaymentBreakdownRecord
import org.example.project.features.zBon.domain.models.EmployeeZBonSummaryRecord
import org.example.project.features.zBon.domain.models.NewEmployeeZBonPaymentBreakdown
import org.example.project.features.zBon.domain.models.NewEmployeeZBonSummary
import org.example.project.features.zBon.domain.models.NewTaxGroup
import org.example.project.features.zBon.domain.models.NewZBon
import org.example.project.features.zBon.domain.models.NewZBonPaymentSummary
import org.example.project.features.zBon.domain.models.NewZBonPromotionSummary
import org.example.project.features.zBon.domain.models.NewZBonStammTerminal
import org.example.project.features.zBon.domain.models.TaxGroupRecord
import org.example.project.features.zBon.domain.models.ZBonKassenStammdaten
import org.example.project.features.zBon.domain.models.ZBonPaymentSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonPromotionSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonStammdaten
import org.example.project.features.zBon.domain.models.ZBonTotals
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbonparity.breakdownRows
import org.example.project.testutils.seed.zbonparity.employeeSummaryRow
import org.example.project.testutils.seed.zbonparity.employeeSummaryRows
import org.example.project.testutils.seed.zbonparity.paymentSummaryRows
import org.example.project.testutils.seed.zbonparity.promotionSummaryRows
import org.example.project.testutils.seed.zbonparity.stammTerminalRows
import org.example.project.testutils.seed.zbonparity.taxGroupRows
import org.example.project.testutils.seed.zbonparity.zBonRow
import org.example.project.testutils.seed.zbonparity.zBonRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [org.example.project.features.zBon.data.repository.ZBonRecordRepositoryImpl] and the summary repository on TestDb,
 * against the stored rows: a closing taken by the real services (a tipped day, closed through `POST /api/z-bon`) reads
 * back field by field as the rows read in plain SQL (`ZBonStoredRows`; on H2 over the Exposed bridge the reference was the
 * `ZBon` entity), and every write query stores what the SQL read then shows. Each write and its read-back run in
 * separate transactions. The same holds for the five summary tables.
 */
@DisplayName("Z-Bon records against the stored rows")
@Tag("testdb")
class ZBonRecordBridgeTest {
    private lateinit var db: TestDbScope
    private val fixture by lazy { ClosingTippedDay(db.seed, "zbon-record-bridge", "ZRB") }
    private val day = listOf(Sale("anna", "3.00"), Sale("anna", "2.00", byCard = true), Sale("bert", "4.00"))

    private fun <T> read(block: ZBonRecordRepository.() -> T): T = db.seed.read { db.seed.repository<ZBonRecordRepository>().block() }

    private fun <T> write(block: ZBonRecordRepository.() -> T): T = db.seed.write { db.seed.repository<ZBonRecordRepository>().block() }

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `every read of a real closing equals the stored row, field by field`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val closed = fixture.close(client)
            val stored = checkNotNull(db.sql.zBonRow(closed.id))
            val record = read { findById(closed.id) }
            assertEquals(stored, record)
            assertNotNull(record!!.stammName, "the closing took its shop snapshot")
            assertNotNull(record.stammKasseSnapshotAt, "the closing took its Kassen snapshot")

            val shopId = stored.shopInfoId
            assertEquals(db.sql.zBonRows(), read { all() })
            assertEquals(db.sql.zBonRows().maxBy { it.id }, read { latestById() })
            assertEquals(stored, read { latestByCreatedAt() })
            assertEquals(db.sql.long("SELECT max(zbon_nummer) FROM zbon WHERE shop_info_id = ?", shopId), read { maxNummerOfShop(shopId) })
            assertNull(read { maxNummerOfShop(shopId + 1) })
            assertEquals(stored, read { byNummer(stored.zbonNummer) })
            assertEquals(stored, read { firstOverlapping(shopId, stored.startTime) })
            assertNull(read { firstOverlapping(shopId, stored.endTime) })
            assertEquals(listOf(stored), read { endedBetween(stored.endTime, stored.endTime) })
            assertEquals(listOf(stored), read { recent(5) })
            assertEquals(listOf(stored), read { overlappingDays(stored.startTime, stored.startTime) })
            assertEquals(emptyList(), read { withoutStammdaten(shopId) })
            assertEquals(emptyList(), read { withoutKassenStammdatenOfShop(shopId) })
            assertEquals(emptyList(), read { withoutKassenStammdaten() })

            val terminals = db.sql.stammTerminalRows(closed.id)
            assertTrue(terminals.isNotEmpty(), "the fiscal terminal was snapshotted")
            assertEquals(terminals, read { stammTerminalsOf(closed.id) })
        }

    @Test
    fun `every write through the repository stores what the stored row shows`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val closed = fixture.close(client)
            val previous = checkNotNull(db.sql.zBonRow(closed.id))
            val start = previous.endTime
            val stammdaten = ZBonStammdaten("Bridge", "Weg 1", "01067", "Dresden", "DEU", stnr = null, ustId = "DE123456789")
            val kassen = ZBonKassenStammdaten(at(10, 0, 1), brand = "B", modell = "M", swBrand = "SB", swVersion = "9.9")
            val newZBon =
                NewZBon(
                    shopInfoId = previous.shopInfoId,
                    employeeId = previous.employeeId,
                    startTime = start,
                    endTime = at(22, 0, 2),
                    createdAt = at(22, 0, 3),
                    zbonNummer = previous.zbonNummer + 1,
                    stammdaten = stammdaten,
                    kassenStammdaten = kassen,
                )
            val id = write { insert(newZBon) }
            assertEquals(db.sql.zBonRow(id), read { findById(id) })
            val inserted = checkNotNull(db.sql.zBonRow(id))
            assertEquals(
                listOf("Bridge", "DE123456789", "9.9", "0.0000"),
                listOf(inserted.stammName, inserted.stammUstId, inserted.stammKasseSwVersion, inserted.totalPosRevenue.toPlainString()),
            )

            val totals =
                ZBonTotals(
                    cancelledAmount = BigDecimal("1.5"),
                    refundAmount = BigDecimal("-2.25"),
                    stornoBillCount = 1,
                    rebookStornoCount = 2,
                    rebookStornoAmount = BigDecimal("-3"),
                    trainingRevenue = BigDecimal("4.04"),
                    trainingBillCount = 3,
                    totalReceivableCleared = BigDecimal("5"),
                    totalPosRevenue = BigDecimal("66.6"),
                    adminTipRevenue = BigDecimal("0.07"),
                    totalDiscounts = BigDecimal("8"),
                    totalPromotions = BigDecimal("9"),
                    openingBalance = previous.closingBalance,
                    expenses = BigDecimal("-10"),
                    cashRevenue = BigDecimal("11.11"),
                    closingBalance = previous.closingBalance + BigDecimal("1.11"),
                    endTime = at(22, 0, 4),
                )
            assertTrue(write { setTotals(id, totals) })
            val totalled = checkNotNull(db.sql.zBonRow(id))
            assertEquals(
                inserted.copy(
                    cancelledAmount = BigDecimal("1.5000"),
                    refundAmount = BigDecimal("-2.2500"),
                    stornoBillCount = 1,
                    rebookStornoCount = 2,
                    rebookStornoAmount = BigDecimal("-3.0000"),
                    trainingRevenue = BigDecimal("4.0400"),
                    trainingBillCount = 3,
                    totalReceivableCleared = BigDecimal("5.0000"),
                    totalPosRevenue = BigDecimal("66.6000"),
                    adminTipRevenue = BigDecimal("0.0700"),
                    totalDiscounts = BigDecimal("8.0000"),
                    totalPromotions = BigDecimal("9.0000"),
                    openingBalance = previous.closingBalance,
                    expenses = BigDecimal("-10.0000"),
                    cashRevenue = BigDecimal("11.1100"),
                    closingBalance = (previous.closingBalance + BigDecimal("1.11")).setScale(4),
                    endTime = at(22, 0, 4),
                ),
                totalled,
            )
            assertEquals(totalled, read { findById(id) })

            // The snapshot fills, on a row whose snapshots are cleared first (as on a pre-snapshot closing).
            db.seed.rows.update("zbon", mapOf("stamm_name" to null, "stamm_kasse_snapshot_at" to null), mapOf("zbon_id" to id))
            assertEquals(listOf(id), read { withoutStammdaten(previous.shopInfoId) })
            assertEquals(listOf(id), read { withoutKassenStammdatenOfShop(previous.shopInfoId) })
            assertEquals(listOf(id), read { withoutKassenStammdaten() }.map { it.id })
            val frozen = stammdaten.copy(name = "Frozen")
            assertEquals(1, write { fillStammdaten(listOf(closed.id, id), frozen) })
            val refrozen = kassen.copy(snapshotAt = at(23, 0, 5), swVersion = "1.0")
            assertEquals(1, write { fillKassenStammdaten(listOf(closed.id, id), refrozen) })
            val filled = checkNotNull(db.sql.zBonRow(id))
            assertEquals(totalled.copy(stammName = "Frozen", stammKasseSnapshotAt = at(23, 0, 5), stammKasseSwVersion = "1.0"), filled)
            assertEquals(previous, db.sql.zBonRow(closed.id))

            val rows =
                listOf(
                    NewZBonStammTerminal("TERM-A", "Brand", "Modell", "SN", "POS-KMP", "1.0"),
                    NewZBonStammTerminal("TERM-B", null, null, null, "ZenBon", null),
                )
            write { insertStammTerminals(id, rows) }
            val stored = db.sql.stammTerminalRows(id).map { it.terminalId to it.terminalSwBrand }
            assertEquals(listOf("TERM-A" to "POS-KMP", "TERM-B" to "ZenBon"), stored)
            assertEquals(rows.map { it.terminalId }, read { stammTerminalsOf(id) }.map { it.terminalId })
            assertEquals(2, write { deleteStammTerminals(id) })
            assertEquals(0, db.sql.stammTerminalRows(id).size)
        }

    @Test
    fun `the summary reads equal the stored rows`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val closed = fixture.close(client)
            val taxGroups = db.sql.taxGroupRows(closed.id)
            val payments = db.sql.paymentSummaryRows(closed.id)
            val employees = db.sql.employeeSummaryRows(closed.id)
            assertTrue(taxGroups.isNotEmpty() && payments.size >= 2 && employees.size >= 2, "the tipped day wrote every summary")
            val breakdowns = employees.associate { it.id to db.sql.breakdownRows(it.id) }.filterValues { it.isNotEmpty() }
            assertTrue(breakdowns.isNotEmpty(), "the tipped day wrote breakdown rows")
            db.seed.read {
                val summaries = db.seed.repository<ZBonSummaryRepository>()
                assertEquals(taxGroups, summaries.taxGroupsOf(closed.id))
                assertEquals(payments, summaries.paymentSummariesOf(closed.id))
                assertEquals(db.sql.promotionSummaryRows(closed.id), summaries.promotionSummariesOf(closed.id))
                assertEquals(employees, summaries.employeeSummariesOf(closed.id))
                assertEquals(breakdowns.toSortedMap(), summaries.breakdownsOf(employees.map { it.id }))
            }
        }

    @Test
    fun `every summary write through the repository stores what the stored rows show`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val closed = fixture.close(client)
            val vatId =
                db.sql
                    .taxGroupRows(closed.id)
                    .first()
                    .vatId
            val paymentTypeId =
                db.sql
                    .paymentSummaryRows(closed.id)
                    .first()
                    .paymentTypeId
            val employeeId =
                db.sql
                    .employeeSummaryRows(closed.id)
                    .first()
                    .employeeId
            val taxGroupsBefore = db.sql.taxGroupRows(closed.id).size
            val created = LocalDateTime(2099, 1, 1, 22, 0, 5, 123_456_000)
            val summaryId =
                db.seed.write {
                    val summaries = db.seed.repository<ZBonSummaryRepository>()
                    summaries.insertTaxGroups(listOf(NewTaxGroup(closed.id, vatId, BigDecimal("1.5"), BigDecimal("-0.25"), BigDecimal("1.25"))))
                    summaries.insertPaymentSummaries(listOf(NewZBonPaymentSummary(closed.id, paymentTypeId, "CHF", BigDecimal("16.9"))))
                    summaries.insertPromotionSummaries(
                        listOf(NewZBonPromotionSummary(closed.id, 4711, "Bridge", "PERCENTAGE", 2, BigDecimal("3.3"), created)),
                    )
                    val id = summaries.insertEmployeeSummary(NewEmployeeZBonSummary(closed.id, employeeId, BigDecimal("0.7"), BigDecimal("-8"), created))
                    summaries.insertBreakdowns(listOf(NewEmployeeZBonPaymentBreakdown(id, paymentTypeId, "CHF", BigDecimal("2.05"))))
                    id
                }

            val taxGroup = db.sql.taxGroupRows(closed.id).maxBy { it.id }
            assertEquals(taxGroupsBefore + 1, db.sql.taxGroupRows(closed.id).size)
            assertEquals(TaxGroupRecord(taxGroup.id, closed.id, vatId, BigDecimal("1.5000"), BigDecimal("-0.2500"), BigDecimal("1.2500")), taxGroup)
            val payment = db.sql.paymentSummaryRows(closed.id).maxBy { it.id }
            assertEquals(ZBonPaymentSummaryRecord(payment.id, closed.id, paymentTypeId, "CHF", BigDecimal("16.9000")), payment)
            val promotion = db.sql.promotionSummaryRows(closed.id).single()
            assertEquals(ZBonPromotionSummaryRecord(promotion.id, closed.id, 4711, "Bridge", "PERCENTAGE", 2, BigDecimal("3.3000"), created), promotion)
            assertEquals(
                EmployeeZBonSummaryRecord(summaryId, closed.id, employeeId, BigDecimal("0.7000"), BigDecimal("-8.0000"), created),
                db.sql.employeeSummaryRow(summaryId),
            )
            val breakdown = db.sql.breakdownRows(summaryId).single()
            assertEquals(EmployeeZBonPaymentBreakdownRecord(breakdown.id, summaryId, paymentTypeId, "CHF", BigDecimal("2.0500")), breakdown)

            db.seed.read {
                val summaries = db.seed.repository<ZBonSummaryRepository>()
                assertEquals(db.sql.taxGroupRows(closed.id), summaries.taxGroupsOf(closed.id))
                assertEquals(db.sql.paymentSummaryRows(closed.id), summaries.paymentSummariesOf(closed.id))
                assertEquals(listOf(promotion), summaries.promotionSummariesOf(closed.id))
                assertEquals(db.sql.employeeSummaryRows(closed.id), summaries.employeeSummariesOf(closed.id))
                assertEquals(mapOf(summaryId to listOf(breakdown)), summaries.breakdownsOf(listOf(summaryId)))
            }
        }

    private companion object {
        /** A time on a fixed day far after the closing, so the inserted row cannot overlap it. */
        fun at(
            hour: Int,
            minute: Int,
            second: Int,
        ) = LocalDateTime(2099, 1, 1, hour, minute, second, 123_456_000)
    }
}
