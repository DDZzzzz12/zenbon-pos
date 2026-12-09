package org.example.project.features.kassenbuch

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.mapper.toGroupedDetailDto
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.kassenbuchEntryViewLoader
import org.example.project.testutils.seed.nextBelegNr
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The transfer link the detail DTO carries: `transferId`, the counter-leg's header id, and the
 * counterparty book's name.
 *
 * The counter-leg id is what the client turns into a "Gegenbuchung" link, and it has no other way
 * to find one — no endpoint queries by `transferId`. So the two degenerate pairings are pinned
 * here as hard behaviour rather than left to chance: both report *no* counter-booking instead of
 * offering an arbitrary leg.
 */
@Tag("testdb")
class KassenbuchTransferLinkMapperTest {
    private lateinit var db: TestDbScope
    private val loader by lazy { db.seed.kassenbuchEntryViewLoader() }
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

    /** One leg of a transfer, booked into [bookId] with [counterpartyBookId] on the other side. */
    private fun leg(
        bookId: Long,
        counterpartyBookId: Long,
        transferId: String,
        amount: String,
    ): Long =
        db.seed.kassenbuchEntry(
            shopId = shop.shopId,
            employeeId = employee.id,
            headerData =
                KassenbuchDto.KassenbuchData(
                    entryType =
                        if (amount.startsWith("-")) {
                            KassenbuchEntryType.CASH_TRANSFER_OUT
                        } else {
                            KassenbuchEntryType.CASH_TRANSFER_IN
                        },
                    belegNr = db.seed.nextBelegNr(shop.shopId, bookId),
                    vorzBetrag = amount,
                    belegDatum = "01.08.2026",
                    belegtext = "Übertrag",
                    cashBookId = bookId,
                    counterpartyBookId = counterpartyBookId,
                    transferId = transferId,
                ),
            lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = amount, ustSatz = null)),
        )

    @Test
    fun `paired legs point at each other and name the counterparty book`() {
        run {
            val kasse = db.seed.fiscalBook(shop.shopId).id
            val tresor = db.seed.cashBook(shop.shopId, "Tresor", false, "1010").id

            val out = leg(kasse, tresor, "transfer-1", "-100.00")
            val into = leg(tresor, kasse, "transfer-1", "100.00")

            val outDto = view(out).toGroupedDetailDto("EUR", linkedDocument = null)
            val inDto = view(into).toGroupedDetailDto("EUR", linkedDocument = null)

            assertEquals("transfer-1", outDto.transferId)
            assertEquals(into, outDto.counterpartyHeaderId)
            assertEquals("Tresor", outDto.counterpartyBookName)

            assertEquals(out, inDto.counterpartyHeaderId)
            assertEquals(db.seed.fiscalBook(shop.shopId).name, inDto.counterpartyBookName)
        }
    }

    @Test
    fun `an entry with no transfer carries no link at all`() {
        run {
            val kasse = db.seed.fiscalBook(shop.shopId).id
            val plain =
                db.seed.kassenbuchEntry(
                    shopId = shop.shopId,
                    employeeId = employee.id,
                    headerData =
                        KassenbuchDto.KassenbuchData(
                            entryType = KassenbuchEntryType.CASH_DEPOSIT,
                            belegNr = db.seed.nextBelegNr(shop.shopId, kasse),
                            vorzBetrag = "10.00",
                            belegDatum = "01.08.2026",
                            belegtext = "Einlage",
                            cashBookId = kasse,
                        ),
                    lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "10.00", ustSatz = null)),
                )

            val dto = view(plain).toGroupedDetailDto("EUR", linkedDocument = null)
            assertNull(dto.transferId)
            assertNull(dto.counterpartyHeaderId)
            assertNull(dto.counterpartyBookName)
        }
    }

    @Test
    fun `a lone leg reports no counter-booking rather than linking to itself`() {
        run {
            val kasse = db.seed.fiscalBook(shop.shopId).id
            val tresor = db.seed.cashBook(shop.shopId, "Tresor", false, "1010").id

            val orphan = leg(kasse, tresor, "transfer-orphan", "-100.00")

            val dto = view(orphan).toGroupedDetailDto("EUR", linkedDocument = null)
            assertEquals("transfer-orphan", dto.transferId)
            assertNull(dto.counterpartyHeaderId)
            // The book is still named — the transfer's destination is known even when its
            // partner row is not.
            assertEquals("Tresor", dto.counterpartyBookName)
        }
    }

    @Test
    fun `a third leg sharing the transfer id makes every leg report none`() {
        run {
            val kasse = db.seed.fiscalBook(shop.shopId).id
            val tresor = db.seed.cashBook(shop.shopId, "Tresor", false, "1010").id

            val first = leg(kasse, tresor, "transfer-ambiguous", "-100.00")
            val second = leg(tresor, kasse, "transfer-ambiguous", "100.00")
            val third = leg(tresor, kasse, "transfer-ambiguous", "100.00")

            assertNull(view(first).toGroupedDetailDto("EUR", linkedDocument = null).counterpartyHeaderId)
            assertNull(view(second).toGroupedDetailDto("EUR", linkedDocument = null).counterpartyHeaderId)
            assertNull(view(third).toGroupedDetailDto("EUR", linkedDocument = null).counterpartyHeaderId)
        }
    }

    /** [header]'s view, read in the open transaction. */
    private fun view(header: Long) = db.seed.read { loader.load(header) }!!
}
