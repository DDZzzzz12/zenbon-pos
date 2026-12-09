package org.example.project.features.zBon

import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.documentIds
import org.example.project.testutils.seed.zbon.headersWhere
import org.example.project.testutils.seed.zbon.tipPayoutsOf
import org.example.project.testutils.testJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The Z-Bon's in-closing writers (the cash tip payout, the bank/payroll settlement, the drawer count's difference)
 * write their Kassenbuch rows, document links and payout rows through records, inside the closing's entity
 * transaction, while the top-up and the daily Geldtransit go through the transfer legs.
 *
 * Pinned on one closing that has every in-closing writer active: after the commit, every in-closing entry still
 * carries the link its bridged write set, and the sweep's record write (lock + `zbon_id`) did not overwrite it: the
 * link and the sweep write different columns. (That the closing never reaches the entity Kassenbuch repository needs
 * no test: `ZBonServiceImpl` takes none.)
 *
 * The rows themselves, byte for byte, are the `kassenbuch-writes/in-closing` goldens (`FiscalInClosingWriteGoldenTest`).
 */
@DisplayName("Z-Bon in-closing writers on records")
@Tag("testdb")
class ZBonInClosingWritersOnRecordsTest {
    private lateinit var db: TestDbScope
    private val fixture by lazy { ClosingTippedDay(db.seed, "in-closing-records-device", "ICR") }
    private var tresorId = 0L

    private val day =
        listOf(
            Sale("anna", "3.00"),
            Sale("anna", "2.00", byCard = true),
            Sale("bert", "4.00"),
        )

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `the in-closing writers book through records and their links survive the sweep`() =
        testDbApp(
            setupData = {
                db = it
                fixture.seed(day)
                tresorId = fixture.routeTakingsToSafe()
                fixture.fund(tresorId, "10.00")
            },
        ) { client, _ ->
            try {
                val response =
                    fixture.closeWith(
                        client,
                        ZBonDto.CreateZBonRequestDto(
                            // 47.00 cash takings + 3.00 top-up − 5.00 payout = 45.00 expected; 44.00 counted.
                            countedAmount = "44.00",
                            tipPayouts =
                                listOf(
                                    ZBonDto.CreateTipPayoutRequestDto(employeeId = waiter("anna"), amount = "5.00"),
                                    ZBonDto.CreateTipPayoutRequestDto(
                                        employeeId = waiter("bert"),
                                        amount = "4.00",
                                        method = TipPayoutMethod.BANK_PAYROLL,
                                    ),
                                ),
                            topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresorId, amount = "3.00"),
                        ),
                    )
                val body = response.bodyAsText()
                assertEquals(HttpStatusCode.Created, response.status, body)
                val zBonId = testJson.decodeFromString(ZBonDto.ZBonResponseDto.serializer(), body).id

                assertLinksSurvivedTheSweep(zBonId)
            } finally {
                fixture.stopRoutingToSafe()
            }
        }

    private fun assertLinksSurvivedTheSweep(zBonId: Long) {
        val inClosing =
            db.headersWhere(
                "zbon_id = ? AND entry_type IN (?, ?)",
                zBonId,
                KassenbuchEntryType.CASH_WITHDRAWAL,
                KassenbuchEntryType.CASH_SHORTAGE,
            )
        assertEquals(
            listOf(KassenbuchEntryType.CASH_WITHDRAWAL, KassenbuchEntryType.CASH_SHORTAGE),
            inClosing.sortedBy { it.id }.map { it.entryType },
            "the payout, then the count's shortage",
        )
        val documentIds = db.documentIds()
        inClosing.forEach { header ->
            val linked = assertNotNull(header.linkedDocumentId, "entry ${header.belegNr} lost its Eigenbeleg link")
            assertEquals(true, linked in documentIds, "entry ${header.belegNr} links a stored document")
            assertEquals(true, header.isLocked, "entry ${header.belegNr} is swept into the closing")
        }
        val shortage = inClosing.single { it.entryType == KassenbuchEntryType.CASH_SHORTAGE }
        assertEquals(0, BigDecimal("1.00").compareTo(shortage.totalAmount.abs()), "45.00 expected, 44.00 counted")

        val payoutHeader = inClosing.single { it.entryType == KassenbuchEntryType.CASH_WITHDRAWAL }
        val payouts = db.seed.tipPayoutsOf(zBonId)
        assertEquals(
            setOf(TipPayoutMethod.CASH to payoutHeader.id, TipPayoutMethod.BANK_PAYROLL to null),
            payouts.map { it.method to it.kassenbuchHeaderId }.toSet(),
        )
    }

    private fun waiter(key: String) = fixture.waiters.getValue(key).toString()
}
