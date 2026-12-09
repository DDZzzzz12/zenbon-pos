package org.example.project.features.kassenbuch

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinkResolver
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [KassenbuchDocumentLinkResolver]'s batched summary (`findLinkedKassenbuchFor`, what the document list and
 * detail show) equals the single one (`findLinkedKassenbuch`, behind `countLinks` and the delete refusal), field
 * by field, and `linkedAmong` names only the linked documents. The entries are written by the row builder and read
 * back through the record repository.
 */
@DisplayName("KassenbuchDocumentLinkResolver — batched and single lookups agree")
@Tag("testdb")
class KassenbuchDocumentLinkResolverBatchTest {
    private lateinit var db: TestDbScope

    private val resolver by lazy { KassenbuchDocumentLinkResolver(KassenbuchRecordRepositoryImpl(db.engine)) }
    private val documents by lazy { ClosingDocuments(db.seed) }

    @Test
    fun `the batched summaries equal the single summaries and linkedAmong names only linked documents`() =
        testDbApp(setupData = {
            db = it
            db.seed.shop()
            db.seed.admin()
        }) { _, _ ->
            val (first, second, unlinked) =
                run {
                    Triple(document("beleg-1.pdf"), document("beleg-2.pdf"), document("ohne-eintrag.pdf"))
                }
            entryLinkedTo(first, belegNr = "2026-03-0001", belegtext = "Büromaterial", total = "-12.3400")
            entryLinkedTo(second, belegNr = "2026-03-0002", belegtext = "Porto", total = "-4.5000")

            db.seed.read {
                val ids = listOf(first, second, unlinked)
                val single = ids.mapNotNull { id -> resolver.findLinkedKassenbuch(id)?.let { id to it } }.toMap()

                assertEquals(setOf(first, second), single.keys, "fixture: two linked documents")
                assertEquals(single, resolver.findLinkedKassenbuchFor(ids))
                assertEquals(setOf(first, second), resolver.linkedAmong(ids))
                assertTrue(resolver.findLinkedKassenbuchFor(emptyList()).isEmpty())
                assertTrue(resolver.linkedAmong(emptyList()).isEmpty())
            }
        }

    private fun document(filename: String): Long =
        documents
            .create(
                filename = filename,
                fileType = "EIGENBELEG",
                filePath = "documents/$filename",
                fileSize = 512L,
                uploadedAt = LocalDateTime(2026, 3, 1, 10, 0),
                uploadedBy = db.seed.employeeByUsername("admin").id,
                contentHash = "hash-$filename",
            ).id

    private fun entryLinkedTo(
        documentId: Long,
        belegNr: String,
        belegtext: String,
        total: String,
    ) {
        val shop = db.seed.firstShop()
        db.fiscalRows.kassenbuchHeader(
            shopId = shop.shopId,
            cashBookId = db.seed.fiscalBook(shop.shopId).id,
            employeeId = db.seed.employeeByUsername("admin").id,
            entryType = KassenbuchEntryType.CASH_EXPENSE,
            belegNr = belegNr,
            belegDatum = "01.03.2026",
            belegtext = belegtext,
            waehrung = "EUR",
            totalAmount = BigDecimal(total),
            currentBalance = BigDecimal("88.0000"),
            tseSigningStatus = TseSigningStatus.SIGNED,
            linkedDocumentId = documentId,
            isLocked = false,
            createdAt = currentTimeStamp(),
        )
    }
}
