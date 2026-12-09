package org.example.project.features.kassenbuch

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.execSql
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.closing.linesOf
import org.example.project.testutils.seed.kassenbuchEntry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("testdb")
class KassenbuchLineKindPersistenceTest {
    private lateinit var db: TestDbScope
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

    @Test
    fun `persists kind and payment type on line items`() {
        val pt = db.seed.paymentType(name = "CARD", isCash = false)
        run {
            val header =
                db.seed.kassenbuchEntry(
                    shopId = shop.shopId,
                    employeeId = employee.id,
                    headerData =
                        KassenbuchDto.KassenbuchData(
                            entryType = KassenbuchEntryType.CASH_SALE,
                            belegNr = "2026-07-0001",
                            vorzBetrag = "80.0",
                            belegDatum = "08.07.2026",
                            belegtext = "ZBon Nr. 1",
                        ),
                    lineItemsData =
                        listOf(
                            KassenbuchDto.LineItemData(vorzBetrag = "100.0", ustSatz = "19"),
                            KassenbuchDto.LineItemData(
                                vorzBetrag = "-20.0",
                                belegtext = "TE:Unbare Zahlung: CARD",
                                kind = KassenbuchLineKind.NON_CASH_PAYMENT,
                                paymentTypeId = pt.id,
                            ),
                        ),
                )
            val lines = db.seed.linesOf(header)
            assertEquals(KassenbuchLineKind.STANDARD, lines[0].kind)
            assertNull(lines[0].paymentTypeId)
            assertEquals(KassenbuchLineKind.NON_CASH_PAYMENT, lines[1].kind)
            assertEquals(pt.id, lines[1].paymentTypeId)
        }
    }

    @Test
    fun `mixed-sign lines accumulate signed sub-balances and header balance`() {
        run {
            val header =
                db.seed.kassenbuchEntry(
                    shopId = shop.shopId,
                    employeeId = employee.id,
                    headerData =
                        KassenbuchDto.KassenbuchData(
                            entryType = KassenbuchEntryType.CASH_EXPENSE,
                            belegNr = "2026-07-0002",
                            vorzBetrag = "-30.56",
                            belegDatum = "08.07.2026",
                            belegtext = "Metro Wareneinkauf",
                        ),
                    lineItemsData =
                        listOf(
                            KassenbuchDto.LineItemData(vorzBetrag = "-23.78", ustSatz = "19"),
                            KassenbuchDto.LineItemData(vorzBetrag = "-131.78", ustSatz = "7"),
                            KassenbuchDto.LineItemData(vorzBetrag = "19.11", ustSatz = "19", kind = KassenbuchLineKind.GUTSCHEIN),
                            KassenbuchDto.LineItemData(vorzBetrag = "105.89", ustSatz = "7", kind = KassenbuchLineKind.GUTSCHEIN),
                        ),
                )
            assertEquals(0, BigDecimal("-30.56").compareTo(db.seed.header(header).totalAmount))
            assertEquals(0, BigDecimal("-30.56").compareTo(db.seed.header(header).currentBalance)) // opening balance 0
            val subs = db.seed.linesOf(header).map { it.subBalance }
            val expected = listOf("-23.78", "-155.56", "-136.45", "-30.56").map { BigDecimal(it) }
            expected.zip(subs).forEachIndexed { i, (exp, act) ->
                assertEquals(0, exp.compareTo(act), "subBalance[$i]: expected $exp, got $act")
            }
        }
    }

    @Test
    fun `negative net-cash entry decreases the balance where legacy abs math would have increased it`() {
        // Pins the deliberate behavioral fix of the signed-accumulation change:
        // a mixed-sign entry whose TOTAL sign opposes the header direction (the
        // Z-Bon shape — a CASH_SALE day where non-cash tenders exceed cash revenue)
        // must DECREASE the balance. The old "isIncoming ? +abs : -abs" math would
        // have booked +30.00 here instead of -30.00.
        run {
            val header =
                db.seed.kassenbuchEntry(
                    shopId = shop.shopId,
                    employeeId = employee.id,
                    headerData =
                        KassenbuchDto.KassenbuchData(
                            entryType = KassenbuchEntryType.CASH_SALE,
                            belegNr = "2026-07-0004",
                            vorzBetrag = "-30.0",
                            belegDatum = "08.07.2026",
                            belegtext = "ZBon Nr. 3",
                        ),
                    lineItemsData =
                        listOf(
                            KassenbuchDto.LineItemData(vorzBetrag = "100.0", ustSatz = "19"),
                            KassenbuchDto.LineItemData(
                                vorzBetrag = "-130.0",
                                belegtext = "TE:Unbare Zahlung: CARD",
                                kind = KassenbuchLineKind.NON_CASH_PAYMENT,
                            ),
                        ),
                )
            assertEquals(0, BigDecimal("-30.00").compareTo(db.seed.header(header).totalAmount))
            assertEquals(0, BigDecimal("-30.00").compareTo(db.seed.header(header).currentBalance)) // opening balance 0
            val subs = db.seed.linesOf(header).map { it.subBalance }
            val expected = listOf("100.00", "-30.00").map { BigDecimal(it) }
            expected.zip(subs).forEachIndexed { i, (exp, act) ->
                assertEquals(0, exp.compareTo(act), "subBalance[$i]: expected $exp, got $act")
            }
        }
    }

    @Test
    fun `V88 backfill patterns classify historical belegtexte`() {
        run {
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_SALE,
                        belegNr = "2026-07-0003",
                        vorzBetrag = "60.0",
                        belegDatum = "08.07.2026",
                        belegtext = "ZBon Nr. 2",
                    ),
                lineItemsData =
                    listOf(
                        KassenbuchDto.LineItemData(vorzBetrag = "100.0", ustSatz = "19", belegtext = "TE19%"),
                        KassenbuchDto.LineItemData(vorzBetrag = "-25.0", belegtext = "TE:Unbare Zahlung: CARD"),
                        KassenbuchDto.LineItemData(vorzBetrag = "-15.0", belegtext = "Unbare Zahlung: EC mit ZBon Nr. 3"),
                    ),
            )
            // Simulate pre-migration rows (kind column freshly defaulted), then run
            // the V88 backfill statement VERBATIM — keep in sync with the migration.
            db.execSql("UPDATE kassenbuch_line_item SET kind = 'STANDARD'")
            db.execSql(
                """
                UPDATE kassenbuch_line_item
                    SET kind = 'NON_CASH_PAYMENT'
                    WHERE belegtext LIKE 'TE:Unbare Zahlung%'
                       OR belegtext LIKE 'Unbare Zahlung%'
                """.trimIndent(),
            )
        }
        run {
            val lines =
                db.sql
                    .longs("SELECT DISTINCT header_id FROM kassenbuch_line_item")
                    .flatMap { db.seed.linesOf(it) }
                    .sortedBy { it.lineNumber }
            assertEquals(KassenbuchLineKind.STANDARD, lines[0].kind) // "TE19%"
            assertEquals(KassenbuchLineKind.NON_CASH_PAYMENT, lines[1].kind) // TE: prefix (2026-03+)
            assertEquals(KassenbuchLineKind.NON_CASH_PAYMENT, lines[2].kind) // legacy prefix (pre 2026-03)
        }
    }
}
