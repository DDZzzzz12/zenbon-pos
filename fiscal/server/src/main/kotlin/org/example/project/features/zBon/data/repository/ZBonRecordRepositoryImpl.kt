package org.example.project.features.zBon.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.zBon.domain.models.NewZBon
import org.example.project.features.zBon.domain.models.NewZBonStammTerminal
import org.example.project.features.zBon.domain.models.ZBonKassenStammdaten
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.models.ZBonStammTerminalRecord
import org.example.project.features.zBon.domain.models.ZBonStammdaten
import org.example.project.features.zBon.domain.models.ZBonTotals
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.fiscal.db.FiscalDatabases
import org.example.project.money.Decimal
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import java.math.BigDecimal
import java.util.UUID

/**
 * [ZBonRecordRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a
 * transaction: every call runs in the caller's. Amounts are written and come back at the column scale (4); the
 * employee id is the lower-case canonical uuid text (UUID on PostgreSQL); a new row's id is read back with
 * `EngineSql.lastInsertId()` right after its insert. Id lists are written in chunks of [IN_LIST_CHUNK].
 */
class ZBonRecordRepositoryImpl(
    private val engine: DatabaseEngine,
) : ZBonRecordRepository {
    private val database = FiscalDatabases.create(engine.driver)
    private val queries = database.zBonQueries
    private val terminals = database.zBonStammTerminalQueries

    override fun insert(z: NewZBon): Long {
        val zero = BigDecimal.ZERO.toDecimal()
        queries.insert(
            shopInfoId = z.shopInfoId,
            employeeId = z.employeeId.toString(),
            startTime = z.startTime,
            endTime = z.endTime,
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
            createdAt = z.createdAt,
            trainingRevenue = zero,
            trainingBillCount = 0,
            refundAmount = zero,
            stornoBillCount = 0,
            rebookStornoCount = 0,
            rebookStornoAmount = zero,
            zbonNummer = z.zbonNummer,
            stammName = z.stammdaten.name,
            stammStrasse = z.stammdaten.strasse,
            stammPlz = z.stammdaten.plz,
            stammOrt = z.stammdaten.ort,
            stammLand = z.stammdaten.land,
            stammStnr = z.stammdaten.stnr,
            stammUstId = z.stammdaten.ustId,
            stammKasseSnapshotAt = z.kassenStammdaten?.snapshotAt,
            stammKasseBrand = z.kassenStammdaten?.brand,
            stammKasseModell = z.kassenStammdaten?.modell,
            stammKasseSwBrand = z.kassenStammdaten?.swBrand,
            stammKasseSwVersion = z.kassenStammdaten?.swVersion,
        )
        return engine.sql.lastInsertId()
    }

    override fun setTotals(
        id: Long,
        totals: ZBonTotals,
    ): Boolean =
        queries
            .updateTotals(
                cancelledAmount = totals.cancelledAmount.toDecimal(),
                refundAmount = totals.refundAmount.toDecimal(),
                stornoBillCount = totals.stornoBillCount.toLong(),
                rebookStornoCount = totals.rebookStornoCount.toLong(),
                rebookStornoAmount = totals.rebookStornoAmount.toDecimal(),
                trainingRevenue = totals.trainingRevenue.toDecimal(),
                trainingBillCount = totals.trainingBillCount.toLong(),
                totalReceivableCleared = totals.totalReceivableCleared.toDecimal(),
                totalPosRevenue = totals.totalPosRevenue.toDecimal(),
                adminTipRevenue = totals.adminTipRevenue.toDecimal(),
                totalDiscounts = totals.totalDiscounts.toDecimal(),
                totalPromotions = totals.totalPromotions.toDecimal(),
                openingBalance = totals.openingBalance.toDecimal(),
                expenses = totals.expenses.toDecimal(),
                cashRevenue = totals.cashRevenue.toDecimal(),
                closingBalance = totals.closingBalance.toDecimal(),
                endTime = totals.endTime,
                id = id,
            ).value == 1L

    override fun findById(id: Long): ZBonRecord? = queries.selectById(id, ::record).executeAsOneOrNull()

    override fun all(): List<ZBonRecord> = queries.selectAll(::record).executeAsList()

    override fun latestById(): ZBonRecord? = queries.selectLatestById(::record).executeAsOneOrNull()

    override fun latestByCreatedAt(): ZBonRecord? = queries.selectLatestByCreatedAt(::record).executeAsOneOrNull()

    override fun maxNummerOfShop(shopId: Long): Long? = queries.selectMaxNummerOfShop(shopId).executeAsOne().MAX

    override fun byNummer(nummer: Long): ZBonRecord? = queries.selectByNummer(nummer, ::record).executeAsOneOrNull()

    override fun firstOverlapping(
        shopId: Long,
        start: LocalDateTime,
    ): ZBonRecord? = queries.selectFirstOverlapping(shopId, start, ::record).executeAsOneOrNull()

    override fun endedBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<ZBonRecord> = queries.selectEndedBetween(start = start, end = end, mapper = ::record).executeAsList()

    override fun recent(limit: Int): List<ZBonRecord> = queries.selectRecent(limit.toLong(), ::record).executeAsList()

    override fun overlappingDays(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<ZBonRecord> = queries.selectOverlappingDays(end = end, start = start, mapper = ::record).executeAsList()

    override fun withoutStammdaten(shopId: Long): List<Long> = queries.selectIdsWithoutStammdatenOfShop(shopId).executeAsList()

    override fun fillStammdaten(
        ids: List<Long>,
        s: ZBonStammdaten,
    ): Int =
        ids.distinct().chunked(IN_LIST_CHUNK).sumOf { chunk ->
            queries
                .fillStammdaten(
                    stammName = s.name,
                    stammStrasse = s.strasse,
                    stammPlz = s.plz,
                    stammOrt = s.ort,
                    stammLand = s.land,
                    stammStnr = s.stnr,
                    stammUstId = s.ustId,
                    ids = chunk,
                ).value
                .toInt()
        }

    override fun withoutKassenStammdatenOfShop(shopId: Long): List<Long> = queries.selectIdsWithoutKassenStammdatenOfShop(shopId).executeAsList()

    override fun withoutKassenStammdaten(): List<ZBonRecord> = queries.selectWithoutKassenStammdaten(::record).executeAsList()

    override fun fillKassenStammdaten(
        ids: List<Long>,
        k: ZBonKassenStammdaten,
    ): Int =
        ids.distinct().chunked(IN_LIST_CHUNK).sumOf { chunk ->
            queries
                .fillKassenStammdaten(
                    stammKasseBrand = k.brand,
                    stammKasseModell = k.modell,
                    stammKasseSwBrand = k.swBrand,
                    stammKasseSwVersion = k.swVersion,
                    stammKasseSnapshotAt = k.snapshotAt,
                    ids = chunk,
                ).value
                .toInt()
        }

    override fun insertStammTerminals(
        zBonId: Long,
        rows: List<NewZBonStammTerminal>,
    ) = rows.forEach { row ->
        terminals.insert(
            zBonId = zBonId,
            terminalId = row.terminalId,
            terminalBrand = row.terminalBrand,
            terminalModell = row.terminalModell,
            terminalSeriennr = row.terminalSeriennr,
            terminalSwBrand = row.terminalSwBrand,
            terminalSwVersion = row.terminalSwVersion,
        )
    }

    override fun stammTerminalsOf(zBonId: Long): List<ZBonStammTerminalRecord> = terminals.selectOfClosing(zBonId, ::ZBonStammTerminalRecord).executeAsList()

    override fun deleteStammTerminals(zBonId: Long): Int = terminals.deleteOfClosing(zBonId).value.toInt()

    override fun createdIn(
        start: LocalDateTime,
        endExclusive: LocalDateTime,
    ): List<ZBonRecord> = queries.selectCreatedIn(start = start, endExclusive = endExclusive, mapper = ::record).executeAsList()

    override fun closedIn(
        start: LocalDateTime,
        endExclusive: LocalDateTime,
    ): List<ZBonRecord> = queries.selectClosedIn(start = start, endExclusive = endExclusive, mapper = ::record).executeAsList()

    override fun lastClosedBefore(before: LocalDateTime): ZBonRecord? = queries.selectLastClosedBefore(before, ::record).executeAsOneOrNull()

    override fun findByIds(ids: Collection<Long>): Map<Long, ZBonRecord> =
        ids
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectByIds(chunk, ::record).executeAsList() }
            .sortedBy { it.id }
            .associateBy { it.id }

    /** One row of the explicit column list every full select in `ZBon.sq` shares, in the record's order. */
    @Suppress("LongParameterList")
    private fun record(
        id: Long,
        shopInfoId: Long,
        employeeId: String,
        startTime: LocalDateTime,
        endTime: LocalDateTime,
        cancelledAmount: Decimal,
        totalDiscounts: Decimal,
        totalPromotions: Decimal,
        totalPosRevenue: Decimal,
        totalReceivableCleared: Decimal,
        adminTipRevenue: Decimal,
        openingBalance: Decimal,
        expenses: Decimal,
        cashRevenue: Decimal,
        closingBalance: Decimal,
        createdAt: LocalDateTime,
        trainingRevenue: Decimal,
        trainingBillCount: Long,
        refundAmount: Decimal,
        stornoBillCount: Long,
        rebookStornoCount: Long,
        rebookStornoAmount: Decimal,
        zbonNummer: Long,
        stammName: String?,
        stammStrasse: String?,
        stammPlz: String?,
        stammOrt: String?,
        stammLand: String?,
        stammStnr: String?,
        stammUstId: String?,
        stammKasseSnapshotAt: LocalDateTime?,
        stammKasseBrand: String?,
        stammKasseModell: String?,
        stammKasseSwBrand: String?,
        stammKasseSwVersion: String?,
    ) = ZBonRecord(
        id = id,
        shopInfoId = shopInfoId,
        employeeId = UUID.fromString(employeeId),
        startTime = startTime,
        endTime = endTime,
        cancelledAmount = cancelledAmount.toBigDecimal(),
        totalDiscounts = totalDiscounts.toBigDecimal(),
        totalPromotions = totalPromotions.toBigDecimal(),
        totalPosRevenue = totalPosRevenue.toBigDecimal(),
        totalReceivableCleared = totalReceivableCleared.toBigDecimal(),
        adminTipRevenue = adminTipRevenue.toBigDecimal(),
        openingBalance = openingBalance.toBigDecimal(),
        expenses = expenses.toBigDecimal(),
        cashRevenue = cashRevenue.toBigDecimal(),
        closingBalance = closingBalance.toBigDecimal(),
        createdAt = createdAt,
        trainingRevenue = trainingRevenue.toBigDecimal(),
        trainingBillCount = trainingBillCount.toInt(),
        refundAmount = refundAmount.toBigDecimal(),
        stornoBillCount = stornoBillCount.toInt(),
        rebookStornoCount = rebookStornoCount.toInt(),
        rebookStornoAmount = rebookStornoAmount.toBigDecimal(),
        zbonNummer = zbonNummer,
        stammName = stammName,
        stammStrasse = stammStrasse,
        stammPlz = stammPlz,
        stammOrt = stammOrt,
        stammLand = stammLand,
        stammStnr = stammStnr,
        stammUstId = stammUstId,
        stammKasseSnapshotAt = stammKasseSnapshotAt,
        stammKasseBrand = stammKasseBrand,
        stammKasseModell = stammKasseModell,
        stammKasseSwBrand = stammKasseSwBrand,
        stammKasseSwVersion = stammKasseSwVersion,
    )

    private companion object {
        /** Ids per `IN` list, below every engine's bind-parameter limit. */
        const val IN_LIST_CHUNK = 500
    }
}
