package org.example.project.features.kassenbuch

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.currentBalance
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.nextBelegNr
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

@Tag("testdb")
class CashBookScopedBalanceTest {
    private lateinit var db: TestDbScope
    private var shopId = 0L
    private lateinit var employeeId: UUID

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shopId = db.seed.shop().shopId
        employeeId = db.seed.admin().id
    }

    @AfterEach
    fun teardown() = db.close()

    private fun deposit(
        bookId: Long,
        amount: String,
    ) = db.seed.kassenbuchEntry(
        shopId = shopId,
        employeeId = employeeId,
        headerData =
            KassenbuchDto.KassenbuchData(
                entryType = KassenbuchEntryType.CASH_DEPOSIT,
                belegNr = db.seed.nextBelegNr(shopId, bookId),
                vorzBetrag = amount,
                belegDatum = "01.08.2026",
                belegtext = "Test",
                cashBookId = bookId,
            ),
        // VERIFIED against the real declaration:
        //   LineItemData(vorzBetrag, ustSatz, belegtext, kostmenge, skonto, kind, paymentTypeId)
        // Note `ustSatz` — lowercase u — and that `kind` defaults to STANDARD. There is
        // no KassenbuchLineKind.CASH; the four values are STANDARD, PFAND, GUTSCHEIN,
        // NON_CASH_PAYMENT. CASH_DEPOSIT has carriesVatRate = false, so ustSatz stays null.
        lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = amount, ustSatz = null)),
    )

    @Test
    fun `each book keeps its own running balance`() {
        val kasse = db.seed.fiscalBook(shopId).id
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id

        deposit(kasse, "100.00")
        deposit(tresor, "500.00")
        deposit(kasse, "50.00")

        assertEquals(0, BigDecimal("150.00").compareTo(db.seed.currentBalance(shopId, kasse)))
        assertEquals(0, BigDecimal("500.00").compareTo(db.seed.currentBalance(shopId, tresor)))
    }

    @Test
    fun `each book keeps its own belegNr series`() {
        val kasse = db.seed.fiscalBook(shopId).id
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id

        deposit(kasse, "100.00")
        deposit(kasse, "100.00")
        val tresorNr = db.seed.nextBelegNr(shopId, tresor)

        assertEquals(1, tresorNr.substringAfterLast('-').toInt())
    }

    @Test
    fun `a null cashBookId draws from the fiscal book's series, not a global max`() {
        db.seed.fiscalBook(shopId)
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id

        // Three entries in the TRESOR only. Under the old global-max behaviour these would
        // advance the number every book sees, so the Ladenkasse's next Beleg would come back
        // as 0004 and its own Belegnummernkreis would be gapped 0001-0003.
        deposit(tresor, "10.00")
        deposit(tresor, "10.00")
        deposit(tresor, "10.00")

        val kasseNext = db.seed.nextBelegNr(shopId)

        assertEquals(
            1,
            kasseNext.substringAfterLast('-').toInt(),
            "the Ladenkasse has no entries yet, so its first Beleg must be 0001 — got $kasseNext",
        )
    }
}
