package org.example.project.features.kassenbuch

import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.Isolation
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.JoinedRowWriter
import org.example.project.testutils.seed.firstShop
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

/**
 * The shape of `ZBonServiceImpl.createReport` around its report PDF, reduced to what the PDF's
 * transaction handling can affect: one REPEATABLE_READ write transaction of the test's engine writes a Kassenbuch
 * entry, stores the report best-effort (`try { recordZBonReport(renderZBonReport(...), ...) } catch (e: Exception)
 * { warn }`), and then writes more (the real closing goes on to favourites, Geldtransit legs and signing).
 */
object ZBonClosingFixture {
    /** The entry written before the report and the one written after the caught failure. */
    data class Outcome(
        val before: Boolean,
        val after: Boolean,
        val beforeLinkedDocumentId: Long?,
    )

    suspend fun closing(
        db: TestDbScope,
        documents: KassenbuchDocuments,
        employeeId: UUID,
        tag: String,
    ) {
        db.engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) {
            val earlier = header(db, "$tag-A")
            try {
                val report = kotlinx.coroutines.runBlocking { documents.renderZBonReport(zBon(Math.floorMod(tag.hashCode(), 100_000).toLong())) }
                documents.recordZBonReport(report, employeeId, earlier)
            } catch (e: Exception) {
                // createReport's best-effort catch: "failed to generate Z-Bon PDF ..., report still created"
            }
            header(db, "$tag-B")
        }
    }

    fun outcome(
        db: TestDbScope,
        tag: String,
    ): Outcome {
        fun linked(belegNr: String) = db.sql.rows("SELECT linked_document_id FROM kassenbuch_header WHERE beleg_nr = ?", belegNr)
        val before = linked("$tag-A").singleOrNull()
        val after = linked("$tag-B").singleOrNull()
        return Outcome(before != null, after != null, (before?.get("linked_document_id") as Number?)?.toLong())
    }

    /**
     * Entry [headerId]'s `linked_document_id`, read through the record repository in the caller's transaction when one
     * is open (its own read transaction otherwise).
     */
    fun linkedDocumentIdBySql(
        db: TestDbScope,
        headerId: Long,
    ): Long? {
        val read = {
            checkNotNull(
                db.seed.repository<KassenbuchRecordRepository>().findHeader(headerId),
            ) { "no kassenbuch_header row $headerId" }.linkedDocumentId
        }
        return if (db.engine.transactor.isInTransaction()) read() else db.seed.read(read)
    }

    fun admin(db: TestDbScope): UUID = db.seed.employeeByUsername("admin").id

    /**
     * As `GeneratedDocumentRollbackTest` builds one: a signed Z-Bon aggregate in the fiscal book, by `admin` (a shape no
     * writer stores, so a hand-built row). Written inside the caller's transaction when one is open on this thread (as
     * the H2 entity insert was), else in its own; its id.
     */
    fun header(
        db: TestDbScope,
        belegNr: String,
    ): Long {
        val shop = db.seed.firstShop()
        val columns =
            arrayOf(
                "shop_id" to shop.shopId,
                "cash_book_id" to fiscalBookId(db, shop.shopId),
                "employee_id" to admin(db),
                "entry_type" to KassenbuchEntryType.CASH_SALE,
                "beleg_nr" to belegNr,
                "beleg_datum" to "01.03.2026",
                "belegtext" to "Tageseinnahmen",
                "waehrung" to "EUR",
                "total_amount" to BigDecimal("10.0000"),
                "current_balance" to BigDecimal("10.0000"),
                "tse_signing_status" to TseSigningStatus.SIGNED,
                "is_locked" to false,
                "is_zbon_aggregate" to true,
                "created_at" to currentTimeStamp(),
            )
        return if (db.engine.transactor.isInTransaction()) {
            JoinedRowWriter(db.engine).insert("kassenbuch_header", *columns)
        } else {
            db.seed.rows.insert("kassenbuch_header", *columns)
        }
    }

    private fun fiscalBookId(
        db: TestDbScope,
        shopId: Long,
    ): Long =
        db.seed.repository<org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository>().let { books ->
            if (db.engine.transactor.isInTransaction()) books.fiscalBookFor(shopId).id else db.seed.fiscalBook(shopId).id
        }

    fun zBon(number: Long) =
        ZBonDto.ZBonResponseDto(
            id = number,
            zbonNummer = number,
            shopInfoId = 1,
            shopName = "Test Shop",
            employeeNumber = "ADM001",
            startTime = "2026-03-01T08:00:00",
            endTime = "2026-03-01T22:00:00",
            cancelledAmount = "0.00",
            totalRevenue = "10.00",
            openingBalance = "0.00",
            expenses = "0.00",
            closingBalance = "10.00",
            createdAt = "2026-03-01T22:00:00",
        )
}
