package org.example.project.features.document

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.createLink
import org.example.project.testutils.seed.documents.signedKassenbuchEntryRow
import org.example.project.testutils.seed.documents.softDelete
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Pins `getUnlinkedDocuments` on today's code: which documents count as linked (either side of a
 * document link, or a Kassenbuch entry), the bank-statement exception, the filters, the inactive
 * rows and the newest-first paging.
 *
 * Seven documents, each with a distinct `uploaded_at`:
 * - `linked` (INVOICE, 02-02) is the document side of a link to `statement`;
 * - `statement` (BANK_STATEMENT, 02-01) is the statement side;
 * - `kassenbuch` (INVOICE, 02-03) is linked to a Kassenbuch entry;
 * - `alpha` (INVOICE, 03-05 10:00), `beta` (CONTRACTS, 03-20 09:00), `gamma` (INVOICE, 04-02) are free;
 * - `inactive` (INVOICE, 03-10) is free but soft-deleted.
 */
@Tag("testdb")
@DisplayName("Unlinked documents (characterisation)")
class UnlinkedDocumentsCharacterisationTest {
    private lateinit var repository: TestSeed

    private class Seed(
        val linked: Long,
        val statement: Long,
        val kassenbuch: Long,
        val alpha: Long,
        val beta: Long,
        val gamma: Long,
        val inactive: Long,
    )

    private fun service(): DocumentManagementService = GlobalContext.get().get()

    private fun adminId(): UUID = repository.employeeByUsername("admin").id

    private fun document(
        name: String,
        fileType: String,
        uploadedAt: LocalDateTime,
    ): Long =
        run {
            repository
                .createDocument(
                    filename = name,
                    fileType = fileType,
                    filePath = "/nonexistent/$name",
                    fileSize = 10L,
                    uploadedAt = uploadedAt,
                    uploadedBy = adminId(),
                    contentHash = "hash-$name",
                ).id
        }

    private fun seed(): Seed {
        val statement = document("auszug.pdf", "BANK_STATEMENT", LocalDateTime(2026, 2, 1, 10, 0))
        val linked = document("verknuepft.pdf", "INVOICE", LocalDateTime(2026, 2, 2, 10, 0))
        val kassenbuch = document("kassenbeleg.pdf", "INVOICE", LocalDateTime(2026, 2, 3, 10, 0))
        val alpha = document("alpha-rechnung.pdf", "INVOICE", LocalDateTime(2026, 3, 5, 10, 0))
        val beta = document("beta-vertrag.pdf", "CONTRACTS", LocalDateTime(2026, 3, 20, 9, 0))
        val gamma = document("gamma.pdf", "INVOICE", LocalDateTime(2026, 4, 2, 10, 0))
        val inactive = document("inaktiv.pdf", "INVOICE", LocalDateTime(2026, 3, 10, 10, 0))
        repository.createLink(linked, statement, adminId(), LocalDateTime(2026, 2, 5, 10, 0), null)
        repository.softDelete(inactive)
        repository.signedKassenbuchEntryRow(
            shopId = repository.read { repository.repository<ShopInfoRepository>().first()!!.shopId },
            employeeId = adminId(),
            linkedDocumentId = kassenbuch,
            belegNr = "2026-02-0001",
            belegDatum = "03.02.2026",
            belegtext = "Büromaterial",
            totalAmount = "-12.0000",
            currentBalance = "88.0000",
        )
        return Seed(linked, statement, kassenbuch, alpha, beta, gamma, inactive)
    }

    private fun scenario(check: (Seed) -> Unit) =
        testDbApp(setupData = { db ->
            repository = db.seed
            db.seed.shop()
            db.seed.admin()
        }) { _, _ -> check(seed()) }

    private fun unlinked(
        fileType: String? = null,
        offset: Int = 0,
        limit: Int = 50,
        search: String? = null,
        excludeTypes: List<String> = emptyList(),
        startDate: String? = null,
        endDate: String? = null,
    ): List<Long> = runBlocking { service().getUnlinkedDocuments(fileType, offset, limit, search, excludeTypes, startDate, endDate) }.map { it.id }

    @Test
    fun `documents linked on either side or to a Kassenbuch entry are left out`() =
        scenario { seed ->
            assertEquals(setOf(seed.alpha, seed.beta, seed.gamma), unlinked().toSet())
            assertEquals(setOf(seed.alpha, seed.gamma), unlinked(fileType = "INVOICE").toSet())
        }

    @Test
    fun `bank statements keep their links in the list`() =
        scenario { seed ->
            assertEquals(listOf(seed.statement), unlinked(fileType = "BANK_STATEMENT"))
        }

    @Test
    fun `excludeTypes, search and the date bounds filter`() =
        scenario { seed ->
            assertEquals(setOf(seed.alpha, seed.gamma), unlinked(excludeTypes = listOf("CONTRACTS")).toSet())
            assertEquals(setOf(seed.alpha, seed.gamma, seed.beta), unlinked(excludeTypes = listOf("BANK_STATEMENT")).toSet())
            assertEquals(listOf(seed.beta), unlinked(search = "BETA"), "search is a case-insensitive filename match")
            assertEquals(setOf(seed.alpha, seed.beta, seed.gamma), unlinked(search = " ").toSet(), "a blank search filters nothing")
            assertEquals(
                setOf(seed.alpha, seed.beta),
                unlinked(startDate = "2026-03-01", endDate = "2026-03-31").toSet(),
                "date-only bounds cover the whole start and end day",
            )
            assertEquals(
                setOf(seed.beta),
                unlinked(startDate = "2026-03-20", endDate = "2026-03-20").toSet(),
                "a date-only end bound reaches 23:59:59",
            )
            assertEquals(
                setOf(seed.alpha),
                unlinked(startDate = "2026-03-01", endDate = "2026-03-05T12:00:00").toSet(),
                "an ISO datetime bound is used as given",
            )
            assertEquals(
                emptySet(),
                unlinked(startDate = "2026-03-05T10:00:01", endDate = "2026-03-20T08:59:59").toSet(),
                "both bounds are inclusive at the exact instant only",
            )
        }

    @Test
    fun `inactive documents are left out`() =
        scenario { seed ->
            assertEquals(setOf(seed.alpha), unlinked(startDate = "2026-03-01", endDate = "2026-03-15").toSet())
            assertEquals(false, seed.inactive in unlinked(), "the soft-deleted row is never listed")
        }

    @Test
    fun `newest first, paged`() =
        scenario { seed ->
            assertEquals(listOf(seed.gamma, seed.beta, seed.alpha), unlinked())
            assertEquals(listOf(seed.beta, seed.alpha), unlinked(offset = 1, limit = 2))
            assertEquals(listOf(seed.alpha), unlinked(offset = 2, limit = 2))
        }
}
