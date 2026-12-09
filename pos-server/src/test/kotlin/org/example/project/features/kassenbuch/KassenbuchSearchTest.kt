package org.example.project.features.kassenbuch

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.backdateHeader
import org.example.project.testutils.seed.closing.kassenbuchExportViews
import org.example.project.testutils.seed.kassenbuchEntry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Covers [KassenbuchRecordRepositoryImpl.search], what `KassenbuchService.searchEntries` reads: the "search all
 * periods" escape the adminApp Kassenbuch screen offers when the operator does not know which period an entry
 * sits in.
 *
 * The shop-scoping test is the one that matters most: this is a brand-new query, and this branch
 * already had to close two cross-shop leaks (`getCurrentBalance` and the Z-Bon close lookup).
 */
@Tag("testdb")
class KassenbuchSearchTest {
    private lateinit var db: TestDbScope

    private val records by lazy { KassenbuchRecordRepositoryImpl(db.engine) }
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shop = db.seed.shop()
        employee = db.seed.admin()
    }

    @AfterEach
    fun teardown() = db.close()

    private fun seed(
        targetShop: ShopInfoRecord,
        bookId: Long,
        belegNr: String,
        belegtext: String,
    ): Long =
        run {
            db.seed.kassenbuchEntry(
                shopId = targetShop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_DEPOSIT,
                        belegNr = belegNr,
                        vorzBetrag = "100.00",
                        belegDatum = "15.03.2026",
                        belegtext = belegtext,
                        cashBookId = bookId,
                    ),
                lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "100.00", ustSatz = null)),
            )
        }

    /** Backdates [headerId]'s fiscal timestamp so the date-bounded query cannot see it. */
    private fun backdate(
        headerId: Long,
        at: LocalDateTime,
    ) = run {
        db.seed.backdateHeader(headerId, at)
    }

    @Test
    fun `search finds a belegNr across all periods`() {
        val kasse = db.seed.fiscalBook(shop.shopId).id
        val id = seed(shop, kasse, "2026-03-0042", "Alte Buchung")
        backdate(id, LocalDateTime(2026, 3, 15, 10, 0, 0))

        // Contrast: the date-bounded history query genuinely cannot see it any more, so the
        // search below is proving "no date bounds", not just "the row exists".
        val bounded = run { db.seed.kassenbuchExportViews(shop.shopId, "2026-08-01", "2026-08-31") }
        assertTrue(bounded.none { it.header.id == id }, "fixture is wrong: the entry is still inside the window")

        val found = run { records.search(shop.shopId, "2026-03-0042", null, LIMIT) }
        assertEquals(listOf(id), found.map { it.id })
    }

    @Test
    fun `search matches belegtext case-insensitively`() {
        val kasse = db.seed.fiscalBook(shop.shopId).id
        val id = seed(shop, kasse, "2026-08-0001", "Metro Wareneinkauf")

        val found = run { records.search(shop.shopId, "metro", null, LIMIT) }
        assertEquals(listOf(id), found.map { it.id })
    }

    @Test
    fun `search is scoped to the shop`() {
        val otherShop = db.seed.shop(shopName = "Other Shop")
        val kasse = db.seed.fiscalBook(shop.shopId).id
        val otherKasse = db.seed.fiscalBook(otherShop.shopId).id

        val mine = seed(shop, kasse, "2026-08-0001", "Metro Wareneinkauf")
        seed(otherShop, otherKasse, "2026-08-0001", "Metro Wareneinkauf")

        val found = run { records.search(shop.shopId, "Metro", null, LIMIT) }
        assertEquals(listOf(mine), found.map { it.id })
    }

    @Test
    fun `search honours the cashBookIds filter`() {
        val kasse = db.seed.fiscalBook(shop.shopId).id
        val tresor = run { db.seed.cashBook(shop.shopId, "Tresor", false, "1010").id }

        seed(shop, kasse, "2026-08-0001", "Metro Wareneinkauf")
        val inTresor = seed(shop, tresor, "2026-08-0002", "Metro Wareneinkauf")

        val found = run { records.search(shop.shopId, "Metro", listOf(tresor), LIMIT) }
        assertEquals(listOf(inTresor), found.map { it.id })
    }

    @Test
    fun `search caps the result count at limit`() {
        val kasse = db.seed.fiscalBook(shop.shopId).id
        repeat(5) { seed(shop, kasse, "2026-08-000$it", "Metro Wareneinkauf") }

        val found = run { records.search(shop.shopId, "Metro", null, 3) }
        assertEquals(3, found.size)
    }

    private companion object {
        /** The service's default search cap. */
        const val LIMIT = 100
    }
}
