package org.example.project.features.zBon

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.zBon.data.repository.ZBonRecordRepositoryImpl
import org.example.project.features.zBon.domain.models.NewZBon
import org.example.project.features.zBon.domain.models.NewZBonStammTerminal
import org.example.project.features.zBon.domain.models.ZBonKassenStammdaten
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.models.ZBonStammTerminalRecord
import org.example.project.features.zBon.domain.models.ZBonStammdaten
import org.example.project.features.zBon.domain.models.ZBonTotals
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [ZBonRecordRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database with the
 * fiscal schema per test through [newEngine].
 *
 * Fixture (raw SQL, inserted in the order 30, 10, 20, 50, 40, so id order differs from insertion order):
 *
 * | id | shop | Nr | start       | end         | created          | shop snapshot | Kassen snapshot |
 * |----|------|----|-------------|-------------|------------------|---------------|-----------------|
 * | 30 | 1    | 2  | 03-02 00:00 | 03-02 22:00 | 03-03 22:00:05   | yes           | yes             |
 * | 10 | 1    | 3  | 03-02 22:00 | 03-03 22:00 | 03-03 22:00:05   | no            | no              |
 * | 20 | 1    | 1  | 03-01 00:00 | 03-02 00:00 | 03-01 23:59      | no            | yes             |
 * | 50 | 2    | 1  | 03-02 22:00 | 03-03 22:00 | 03-03 21:00      | yes           | no              |
 * | 40 | 2    | 9  | 02-27 00:00 | 03-05 10:00 | 03-02 12:00      | no            | no              |
 *
 * So 30 and 10 tie on `created_at`, 10 and 50 tie on `start_time` and `end_time`, number 1 exists in two shops, the
 * highest id (50) is not the latest-created row, and shop 3 has no closing.
 */
abstract class ZBonRecordRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newRepository(engine: DatabaseEngine): ZBonRecordRepository = ZBonRecordRepositoryImpl(engine)

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: ZBonRecordRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine)
        (1L..3L).forEach { execute("INSERT INTO shop_info (shop_id) VALUES ($it)") }
        listOf(OPERATOR, CLOSER).forEach { execute("INSERT INTO employees (employee_id) VALUES ('$it')") }
        zBon(30, shop = 1, nummer = 2, start = at(3, 2, 0, 0), end = at(3, 2, 22, 0), created = at(3, 3, 22, 0, 5), stamm = true, kasse = true)
        zBon(10, shop = 1, nummer = 3, start = at(3, 2, 22, 0), end = at(3, 3, 22, 0), created = at(3, 3, 22, 0, 5))
        zBon(20, shop = 1, nummer = 1, start = at(3, 1, 0, 0), end = at(3, 2, 0, 0), created = at(3, 1, 23, 59), kasse = true)
        zBon(50, shop = 2, nummer = 1, start = at(3, 2, 22, 0), end = at(3, 3, 22, 0), created = at(3, 3, 21, 0), stamm = true)
        zBon(40, shop = 2, nummer = 9, start = at(2, 27, 0, 0), end = at(3, 5, 10, 0), created = at(3, 2, 12, 0))
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun execute(sql: String) = inTransaction { engine.driver.execute(null, sql, 0) }

    private fun LocalDateTime?.literal(): String = this?.let { "'${LocalDateTimeTextAdapter.encode(it)}'" } ?: "NULL"

    private fun String?.literal(): String = this?.let { "'$it'" } ?: "NULL"

    /**
     * A `zbon` row whose figures and counts derive from [id] (so every row differs); [stamm] and [kasse] decide whether
     * the two snapshots are present.
     */
    @Suppress("LongParameterList")
    private fun zBon(
        id: Long,
        shop: Long,
        nummer: Long,
        start: LocalDateTime,
        end: LocalDateTime,
        created: LocalDateTime,
        stamm: Boolean = false,
        kasse: Boolean = false,
    ) = execute(
        "INSERT INTO zbon (zbon_id, shop_info_id, employee_id, start_time, end_time, cancelled_amount, total_discounts, " +
            "total_promotions, total_pos_revenue, total_receivable_cleared, admin_tip_revenue, opening_balance, expenses, " +
            "cash_revenue, closing_balance, created_at, training_revenue, training_bill_count, refund_amount, " +
            "storno_bill_count, rebook_storno_count, rebook_storno_amount, zbon_nummer, stamm_name, stamm_strasse, " +
            "stamm_plz, stamm_ort, stamm_land, stamm_stnr, stamm_ustid, stamm_kasse_snapshot_at, stamm_kasse_brand, " +
            "stamm_kasse_modell, stamm_kasse_sw_brand, stamm_kasse_sw_version) VALUES ($id, $shop, '$OPERATOR', " +
            "${start.literal()}, ${end.literal()}, '$id.1000', '$id.2000', '$id.3000', '$id.4000', '$id.5000', " +
            "'$id.6000', '$id.7000', '-$id.8000', '$id.9000', '$id.0100', ${created.literal()}, '$id.0200', ${id + 1}, " +
            "'-$id.0300', ${id + 2}, ${id + 3}, '-$id.0400', $nummer, " +
            (if (stamm) "'Laden $id', 'Hauptstr. $id', '01067', 'Dresden', 'DEU', '201/123/$id', NULL" else "NULL, NULL, NULL, NULL, NULL, NULL, NULL") +
            ", " +
            (if (kasse) "${at(3, 4, 8, 0, 0, 250_001).literal()}, 'Brand $id', 'Modell $id', 'SW $id', '1.$id'" else "NULL, NULL, NULL, NULL, NULL") +
            ")",
    )

    private fun terminalRow(
        id: Long,
        zBonId: Long,
        terminalId: String,
    ) = execute(
        "INSERT INTO zbon_stamm_terminals (id, zbon_id, terminal_id, terminal_brand, terminal_modell, terminal_seriennr, " +
            "terminal_sw_brand, terminal_sw_version) VALUES ($id, $zBonId, '$terminalId', NULL, 'M', NULL, 'POS-KMP', NULL)",
    )

    private fun ids(rows: List<ZBonRecord>) = rows.map { it.id }

    @Test
    fun `insert and findById round-trip every column at column scale`() {
        val start = at(3, 6, 0, 0)
        val end = at(3, 6, 23, 1, 2, 345_678)
        val created = at(3, 6, 23, 1, 2, 345_679)
        val snapshotAt = at(3, 6, 23, 1, 2, 400_000)
        val stammdaten = ZBonStammdaten("Laden", "Hauptstr. 1", "01067", "Dresden", "DEU", stnr = "201/123/45678", ustId = null)
        val kassen = ZBonKassenStammdaten(snapshotAt, brand = "ZenBon", modell = "Desktop POS", swBrand = "ZenBon", swVersion = "1.2.4")
        val withKasse = inTransaction { repository.insert(NewZBon(3, UUID.fromString(CLOSER), start, end, created, 1, stammdaten, kassen)) }
        val withoutKasse =
            inTransaction {
                repository.insert(NewZBon(3, UUID.fromString(OPERATOR), start, end, created, 2, stammdaten.copy(stnr = null, ustId = "DE123456789"), null))
            }

        val zero = BigDecimal("0.0000")
        val expected =
            ZBonRecord(
                id = withKasse,
                shopInfoId = 3,
                employeeId = UUID.fromString(CLOSER),
                startTime = start,
                endTime = end,
                cancelledAmount = zero,
                totalDiscounts = zero,
                totalPromotions = zero,
                totalPosRevenue = zero,
                totalReceivableCleared = zero,
                adminTipRevenue = zero,
                openingBalance = zero,
                expenses = zero,
                cashRevenue = zero,
                closingBalance = zero,
                createdAt = created,
                trainingRevenue = zero,
                trainingBillCount = 0,
                refundAmount = zero,
                stornoBillCount = 0,
                rebookStornoCount = 0,
                rebookStornoAmount = zero,
                zbonNummer = 1,
                stammName = "Laden",
                stammStrasse = "Hauptstr. 1",
                stammPlz = "01067",
                stammOrt = "Dresden",
                stammLand = "DEU",
                stammStnr = "201/123/45678",
                stammUstId = null,
                stammKasseSnapshotAt = snapshotAt,
                stammKasseBrand = "ZenBon",
                stammKasseModell = "Desktop POS",
                stammKasseSwBrand = "ZenBon",
                stammKasseSwVersion = "1.2.4",
            )
        val stored = inTransaction { repository.findById(withKasse) }
        assertEquals(expected, stored)
        assertEquals(List(MONEY_COLUMNS) { "0.0000" }, stored!!.money().map { it.toPlainString() })
        assertEquals(
            expected.copy(
                id = withoutKasse,
                employeeId = UUID.fromString(OPERATOR),
                zbonNummer = 2,
                stammStnr = null,
                stammUstId = "DE123456789",
                stammKasseSnapshotAt = null,
                stammKasseBrand = null,
                stammKasseModell = null,
                stammKasseSwBrand = null,
                stammKasseSwVersion = null,
            ),
            inTransaction { repository.findById(withoutKasse) },
        )
        assertNull(inTransaction { repository.findById(999) })
    }

    @Test
    fun `a fixture row reads back every column, amounts at scale 4`() {
        val row = inTransaction { repository.findById(30) }!!
        assertEquals(
            listOf(
                "30.1000",
                "30.2000",
                "30.3000",
                "30.4000",
                "30.5000",
                "30.6000",
                "30.7000",
                "-30.8000",
                "30.9000",
                "30.0100",
                "30.0200",
                "-30.0300",
                "-30.0400",
            ),
            row.money().map { it.toPlainString() },
        )
        assertEquals(listOf(31, 32, 33), listOf(row.trainingBillCount, row.stornoBillCount, row.rebookStornoCount))
        assertEquals(UUID.fromString(OPERATOR), row.employeeId)
        assertEquals(listOf(at(3, 2, 0, 0), at(3, 2, 22, 0), at(3, 3, 22, 0, 5)), listOf(row.startTime, row.endTime, row.createdAt))
        assertEquals(
            listOf("Laden 30", "Hauptstr. 30", "01067", "Dresden", "DEU", "201/123/30", null),
            listOf(row.stammName, row.stammStrasse, row.stammPlz, row.stammOrt, row.stammLand, row.stammStnr, row.stammUstId),
        )
        assertEquals(
            listOf<Any?>(at(3, 4, 8, 0, 0, 250_001), "Brand 30", "Modell 30", "SW 30", "1.30"),
            listOf(row.stammKasseSnapshotAt, row.stammKasseBrand, row.stammKasseModell, row.stammKasseSwBrand, row.stammKasseSwVersion),
        )
        assertEquals(1L to 2L, row.shopInfoId to row.zbonNummer)
    }

    @Test
    fun `setTotals writes exactly the totals and nothing else`() {
        val before = inTransaction { repository.findById(30) }!!
        val untouched = inTransaction { repository.findById(10) }!!
        val totals =
            ZBonTotals(
                cancelledAmount = BigDecimal("1.5"),
                refundAmount = BigDecimal("-2.25"),
                stornoBillCount = 4,
                rebookStornoCount = 5,
                rebookStornoAmount = BigDecimal("-6.125"),
                trainingRevenue = BigDecimal("7"),
                trainingBillCount = 8,
                totalReceivableCleared = BigDecimal("9.0900"),
                totalPosRevenue = BigDecimal("1234.56"),
                adminTipRevenue = BigDecimal("0.07"),
                totalDiscounts = BigDecimal("11.1"),
                totalPromotions = BigDecimal("12.12"),
                openingBalance = BigDecimal("100"),
                expenses = BigDecimal("-13.13"),
                cashRevenue = BigDecimal("14.1400"),
                closingBalance = BigDecimal("101.01"),
                endTime = at(3, 2, 23, 59, 59, 999_999),
            )
        assertTrue(inTransaction { repository.setTotals(30, totals) })

        val expected =
            before.copy(
                cancelledAmount = BigDecimal("1.5000"),
                refundAmount = BigDecimal("-2.2500"),
                stornoBillCount = 4,
                rebookStornoCount = 5,
                rebookStornoAmount = BigDecimal("-6.1250"),
                trainingRevenue = BigDecimal("7.0000"),
                trainingBillCount = 8,
                totalReceivableCleared = BigDecimal("9.0900"),
                totalPosRevenue = BigDecimal("1234.5600"),
                adminTipRevenue = BigDecimal("0.0700"),
                totalDiscounts = BigDecimal("11.1000"),
                totalPromotions = BigDecimal("12.1200"),
                openingBalance = BigDecimal("100.0000"),
                expenses = BigDecimal("-13.1300"),
                cashRevenue = BigDecimal("14.1400"),
                closingBalance = BigDecimal("101.0100"),
                endTime = at(3, 2, 23, 59, 59, 999_999),
            )
        val after = inTransaction { repository.findById(30) }!!
        assertEquals(expected, after)
        assertEquals(expected.money().map { it.toPlainString() }, after.money().map { it.toPlainString() })
        assertEquals(untouched, inTransaction { repository.findById(10) })
        assertFalse(inTransaction { repository.setTotals(999, totals) })
    }

    @Test
    fun `all is every closing in id order`() {
        assertEquals(listOf(10L, 20L, 30L, 40L, 50L), ids(inTransaction { repository.all() }))
    }

    @Test
    fun `latestById and latestByCreatedAt tie-break by id`() {
        assertEquals(50L, inTransaction { repository.latestById() }?.id)
        // 30 and 10 share the latest created_at: the higher id wins.
        assertEquals(30L, inTransaction { repository.latestByCreatedAt() }?.id)
    }

    @Test
    fun `latestById and latestByCreatedAt are null without a closing`() {
        execute("DELETE FROM zbon")
        assertNull(inTransaction { repository.latestById() })
        assertNull(inTransaction { repository.latestByCreatedAt() })
        assertEquals(emptyList(), inTransaction { repository.all() })
    }

    @Test
    fun `maxNummerOfShop is per shop and null for none`() {
        assertEquals(3L, inTransaction { repository.maxNummerOfShop(1) })
        assertEquals(9L, inTransaction { repository.maxNummerOfShop(2) })
        assertNull(inTransaction { repository.maxNummerOfShop(3) })
    }

    @Test
    fun `byNummer spans shops`() {
        // Number 1 exists in shop 1 (id 20) and shop 2 (id 50): the lowest id.
        assertEquals(20L, inTransaction { repository.byNummer(1) }?.id)
        assertEquals(40L, inTransaction { repository.byNummer(9) }?.id)
        assertEquals(10L, inTransaction { repository.byNummer(3) }?.id)
        assertNull(inTransaction { repository.byNummer(7) })
    }

    @Test
    fun `firstOverlapping is per shop and strict on end_time`() {
        // 30 ends exactly at the start: not overlapping; 10 ends after it.
        assertEquals(10L, inTransaction { repository.firstOverlapping(1, at(3, 2, 22, 0)) }?.id)
        // 30 (inserted first) and 10 both end after the start: the lowest id.
        assertEquals(10L, inTransaction { repository.firstOverlapping(1, at(3, 2, 21, 0)) }?.id)
        // 20, 30 and 10 all end after it: the lowest id, not the earliest end (20).
        assertEquals(10L, inTransaction { repository.firstOverlapping(1, at(3, 1, 23, 0)) }?.id)
        assertNull(inTransaction { repository.firstOverlapping(1, at(3, 3, 22, 0)) })
        // Shop 2's 40 ends later than every shop-1 closing; it never answers for shop 1.
        assertEquals(40L, inTransaction { repository.firstOverlapping(2, at(3, 3, 22, 0)) }?.id)
        assertNull(inTransaction { repository.firstOverlapping(3, at(1, 1, 0, 0)) })
    }

    @Test
    fun `endedBetween is inclusive on both ends and ordered start_time desc`() {
        // 20 ends at the lower bound, 10 and 50 at the upper; 40 ends after. 50 and 10 tie on start_time.
        assertEquals(listOf(50L, 10L, 30L, 20L), ids(inTransaction { repository.endedBetween(at(3, 2, 0, 0), at(3, 3, 22, 0)) }))
        assertEquals(listOf(30L), ids(inTransaction { repository.endedBetween(at(3, 2, 0, 0, 0, 1), at(3, 3, 21, 59, 59, 999_999)) }))
        assertEquals(emptyList(), inTransaction { repository.endedBetween(at(3, 6, 0, 0), at(3, 7, 0, 0)) })
    }

    @Test
    fun `recent honours limit and order`() {
        assertEquals(listOf(30L, 10L, 50L), ids(inTransaction { repository.recent(3) }))
        assertEquals(listOf(30L, 10L, 50L, 40L, 20L), ids(inTransaction { repository.recent(10) }))
        assertEquals(listOf(30L), ids(inTransaction { repository.recent(1) }))
    }

    @Test
    fun `overlappingDays includes a closing that started before the window`() {
        // 10 started on 03-02 and ended inside the day; 40 spans the whole window; 30 ended the day before.
        assertEquals(listOf(50L, 10L, 40L), ids(inTransaction { repository.overlappingDays(at(3, 3, 0, 0), at(3, 3, 23, 59, 59)) }))
        // Both bounds inclusive: 30 ends at the window's instant, 10 and 50 start at it.
        assertEquals(listOf(50L, 10L, 30L, 40L), ids(inTransaction { repository.overlappingDays(at(3, 2, 22, 0), at(3, 2, 22, 0)) }))
        assertEquals(emptyList(), inTransaction { repository.overlappingDays(at(3, 6, 0, 0), at(3, 6, 23, 59, 59)) })
    }

    @Test
    fun `withoutStammdaten and fillStammdaten touch only rows with stamm_name NULL`() {
        assertEquals(listOf(10L, 20L), inTransaction { repository.withoutStammdaten(1) })
        assertEquals(listOf(40L), inTransaction { repository.withoutStammdaten(2) })
        assertEquals(emptyList(), inTransaction { repository.withoutStammdaten(3) })

        val snapshotted = inTransaction { repository.findById(30) }!!
        val unfilled = inTransaction { repository.findById(10) }!!
        val s = ZBonStammdaten("Neu", "Neue Str. 2", "04109", "Leipzig", "DE", stnr = null, ustId = "DE999999999")
        // 30 has a snapshot and 999 does not exist: only 10 and 40 are written.
        assertEquals(2, inTransaction { repository.fillStammdaten(listOf(10, 30, 40, 999), s) })

        // Exactly the seven shop-snapshot columns moved, the Kassen snapshot stayed null.
        assertEquals(
            unfilled.copy(
                stammName = "Neu",
                stammStrasse = "Neue Str. 2",
                stammPlz = "04109",
                stammOrt = "Leipzig",
                stammLand = "DE",
                stammStnr = null,
                stammUstId = "DE999999999",
            ),
            inTransaction { repository.findById(10) },
        )
        assertEquals(snapshotted, inTransaction { repository.findById(30) })
        assertNull(inTransaction { repository.findById(20) }!!.stammName)
        assertEquals(listOf(20L), inTransaction { repository.withoutStammdaten(1) })
        assertEquals(emptyList(), inTransaction { repository.withoutStammdaten(2) })
    }

    @Test
    fun `fillStammdaten reaches an id past the first 500 of the list`() {
        val s = ZBonStammdaten("Neu", "Neue Str. 2", "04109", "Leipzig", "DE", stnr = "1", ustId = null)
        assertEquals(1, inTransaction { repository.fillStammdaten((1_000L until 2_200L).toList() + 20L, s) })
        assertEquals("Neu", inTransaction { repository.findById(20) }!!.stammName)
        assertEquals(0, inTransaction { repository.fillStammdaten(emptyList(), s) })
    }

    @Test
    fun `withoutKassenStammdaten and fillKassenStammdaten touch only rows with no snapshot`() {
        assertEquals(listOf(10L), inTransaction { repository.withoutKassenStammdatenOfShop(1) })
        assertEquals(listOf(40L, 50L), inTransaction { repository.withoutKassenStammdatenOfShop(2) })
        assertEquals(emptyList(), inTransaction { repository.withoutKassenStammdatenOfShop(3) })
        val anyShop = inTransaction { repository.withoutKassenStammdaten() }
        assertEquals(listOf(10L to 1L, 40L to 2L, 50L to 2L), anyShop.map { it.id to it.shopInfoId })

        val snapshotted = inTransaction { repository.findById(20) }!!
        val unfilled = inTransaction { repository.findById(40) }!!
        val k = ZBonKassenStammdaten(at(3, 7, 9, 0, 0, 1), brand = "B", modell = "M", swBrand = "SB", swVersion = "2.0")
        assertEquals(2, inTransaction { repository.fillKassenStammdaten((1_000L until 1_600L).toList() + listOf(20L, 40L, 10L), k) })

        assertEquals(
            unfilled.copy(
                stammKasseSnapshotAt = at(3, 7, 9, 0, 0, 1),
                stammKasseBrand = "B",
                stammKasseModell = "M",
                stammKasseSwBrand = "SB",
                stammKasseSwVersion = "2.0",
            ),
            inTransaction { repository.findById(40) },
        )
        assertEquals(snapshotted, inTransaction { repository.findById(20) })
        assertEquals(listOf(50L), ids(inTransaction { repository.withoutKassenStammdaten() }))
    }

    @Test
    fun `stamm terminals round-trip in id order`() {
        terminalRow(7, zBonId = 20, terminalId = "T-SEVEN")
        terminalRow(3, zBonId = 20, terminalId = "T-THREE")
        val rows =
            listOf(
                NewZBonStammTerminal("TERM-1", "Sunmi", "T2", "SN-1", "POS-KMP", "1.2.4"),
                NewZBonStammTerminal("TERM-2", null, null, null, "ZenBon", null),
            )
        inTransaction { repository.insertStammTerminals(30, rows) }
        inTransaction { repository.insertStammTerminals(10, emptyList()) }

        val stored = inTransaction { repository.stammTerminalsOf(30) }
        assertEquals(
            rows.map {
                ZBonStammTerminalRecord(
                    0,
                    30,
                    it.terminalId,
                    it.terminalBrand,
                    it.terminalModell,
                    it.terminalSeriennr,
                    it.terminalSwBrand,
                    it.terminalSwVersion,
                )
            },
            stored.map { it.copy(id = 0) },
        )
        assertTrue(stored[0].id < stored[1].id)
        assertEquals(
            listOf(
                ZBonStammTerminalRecord(3, 20, "T-THREE", null, "M", null, "POS-KMP", null),
                ZBonStammTerminalRecord(7, 20, "T-SEVEN", null, "M", null, "POS-KMP", null),
            ),
            inTransaction { repository.stammTerminalsOf(20) },
        )
        assertEquals(emptyList(), inTransaction { repository.stammTerminalsOf(10) })

        assertEquals(2, inTransaction { repository.deleteStammTerminals(30) })
        assertEquals(emptyList(), inTransaction { repository.stammTerminalsOf(30) })
        assertEquals(listOf(3L, 7L), inTransaction { repository.stammTerminalsOf(20) }.map { it.id })
        assertEquals(0, inTransaction { repository.deleteStammTerminals(10) })
    }

    // --- the DSFinV-K export's and the monthly close's reads ---

    /** Rewrites closing [id] unchanged, so a heap scan on PostgreSQL returns it last rather than in id order. */
    private fun moveToHeapEnd(id: Long) = execute("UPDATE zbon SET stamm_ort = stamm_ort WHERE zbon_id = $id")

    @Test
    fun `createdIn is half-open and ordered by zbon_nummer then id`() {
        moveToHeapEnd(20)

        assertEquals(
            listOf(20L, 50L, 30L, 10L, 40L),
            ids(inTransaction { repository.createdIn(at(3, 1, 0, 0), at(3, 4, 0, 0)) }),
            "number 1 twice (shops 1 and 2): the lower id first",
        )
        assertEquals(
            listOf(20L, 50L, 40L),
            ids(inTransaction { repository.createdIn(at(3, 1, 23, 59), at(3, 3, 22, 0, 5)) }),
            "created_at on the start is in, on the end is out",
        )
        assertEquals(
            listOf(20L, 50L, 30L, 10L, 40L),
            ids(inTransaction { repository.createdIn(at(3, 1, 23, 59), at(3, 3, 22, 0, 5, 1)) }),
            "one microsecond past the end takes the tie at 22:00:05",
        )
        assertEquals(emptyList(), inTransaction { repository.createdIn(at(3, 6, 0, 0), at(3, 7, 0, 0)) })
        val record = inTransaction { repository.createdIn(at(3, 1, 23, 59), at(3, 1, 23, 59, 0, 1)) }.single()
        assertEquals(inTransaction { repository.findById(20) }, record, "the full record")
    }

    @Test
    fun `closedIn is half-open on end_time and ties on start_time by id`() {
        moveToHeapEnd(10)

        assertEquals(
            listOf(20L, 30L),
            ids(inTransaction { repository.closedIn(at(3, 2, 0, 0), at(3, 3, 22, 0)) }),
            "end_time on the start is in, on the end is out",
        )
        assertEquals(
            listOf(20L, 30L, 10L, 50L),
            ids(inTransaction { repository.closedIn(at(3, 2, 0, 0), at(3, 3, 22, 0, 0, 1)) }),
            "10 and 50 start at the same instant: the lower id first",
        )
        assertEquals(
            listOf(40L, 20L, 30L, 10L, 50L),
            ids(inTransaction { repository.closedIn(at(3, 1, 0, 0), at(3, 6, 0, 0)) }),
            "start_time order, not end_time or id order",
        )
        assertEquals(emptyList(), inTransaction { repository.closedIn(at(3, 6, 0, 0), at(3, 7, 0, 0)) })
    }

    @Test
    fun `lastClosedBefore is strict and ties on end_time by id descending`() {
        moveToHeapEnd(50)

        assertEquals(50L, inTransaction { repository.lastClosedBefore(at(3, 4, 0, 0)) }?.id, "10 and 50 end together: the higher id")
        assertEquals(30L, inTransaction { repository.lastClosedBefore(at(3, 3, 22, 0)) }?.id, "an end_time on the bound is not before it")
        assertEquals(50L, inTransaction { repository.lastClosedBefore(at(3, 3, 22, 0, 0, 1)) }?.id, "one microsecond past the tie")
        assertEquals(40L, inTransaction { repository.lastClosedBefore(at(3, 6, 0, 0)) }?.id)
        assertNull(inTransaction { repository.lastClosedBefore(at(3, 2, 0, 0)) }, "nothing ends before the first closing's end")
        assertEquals(inTransaction { repository.findById(40) }, inTransaction { repository.lastClosedBefore(at(3, 6, 0, 0)) })
    }

    @Test
    fun `findByIds returns the existing closings keyed in id order, past 500 ids`() {
        val found = inTransaction { repository.findByIds(listOf(50L) + (1000L until 1600L) + listOf(10L, 30L, 10L)) }

        assertEquals(listOf(10L, 30L, 50L), found.keys.toList())
        assertEquals(inTransaction { repository.findById(30) }, found[30])
        assertEquals(found.keys.toList(), found.values.map { it.id })
        assertEquals(emptyMap(), inTransaction { repository.findByIds(emptyList()) })
        assertEquals(emptyMap(), inTransaction { repository.findByIds(listOf(99L)) })
    }

    private fun ZBonRecord.money(): List<BigDecimal> =
        listOf(
            cancelledAmount,
            totalDiscounts,
            totalPromotions,
            totalPosRevenue,
            totalReceivableCleared,
            adminTipRevenue,
            openingBalance,
            expenses,
            cashRevenue,
            closingBalance,
            trainingRevenue,
            refundAmount,
            rebookStornoAmount,
        )

    private companion object {
        const val MONEY_COLUMNS = 13
        const val OPERATOR = "6f1c2b9e-3a4d-4e5f-8a7b-9c0d1e2f3a4b"
        const val CLOSER = "0b1c2d3e-0000-4000-8000-000000000002"

        /** 2026-[month]-[day]. */
        fun at(
            month: Int,
            day: Int,
            hour: Int,
            minute: Int,
            second: Int = 0,
            micros: Int = 0,
        ) = LocalDateTime(2026, month, day, hour, minute, second, micros * 1_000)
    }
}
