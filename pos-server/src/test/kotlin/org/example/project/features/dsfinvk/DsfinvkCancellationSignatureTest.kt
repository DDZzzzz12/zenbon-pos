package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.setSessionOwner
import org.example.project.testutils.seed.tableSession
import org.example.project.testutils.testApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M2 (isolated audit 2026-07-22): cancelling N items in one action signed **once** over a combined
 * Bestellung-V1 payload, but the export emitted N Vorgänge (`C-1`, `C-2`, …) — one per per-item
 * `Cancellation` row — all carrying that same `TSE_TANR` / `TSE_TA_SIGZ` / `TSE_TA_SIG`.
 *
 * The defect was never "one signature covers several items": **an order of N items already works
 * that way** — one `Orders` row, one `AVBestellung` Vorgang, one signature over all its lines. The
 * defect was the MISMATCH. Because the signature attests to the aggregate payload, a verifier
 * recomputing it over any single `C-n` Beleg gets a different value, so none was individually
 * verifiable, and an auditor saw one transaction number claimed by N Vorgänge (§3.1.2.5:
 * `transactions_tse` holds "die Daten der Transaktionen", one per Vorgang).
 *
 * Fixed by making the export match the signature rather than the other way round: the rows from one
 * cancel action share a `batchId` and are emitted as ONE Vorgang carrying N Bonpos lines — the same
 * shape as an order. Signing per item would also have been consistent, but would have left the
 * system lopsided (ordering 3 items = 1 signature, cancelling them = 3) and burned the device's
 * finite signature counter for no fiscal gain.
 */
@Tag("testdb")
@DisplayName("Each cancellation Vorgang gets its own TSE transaction (M2)")
class DsfinvkCancellationSignatureTest {
    private lateinit var db: FiscalTestDb

    @BeforeEach
    fun openDb() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun closeDb() = db.close()

    private val deviceId = "cancel-sig-device"

    @Test
    fun `three cancelled items form ONE Vorgang sharing ONE TSE transaction`() =
        testApp(
            engine = { db.engine },
            setupData = {
                val manager = db.seed.manager(employeeNumber = "CS_MGR", username = "cs_mgr")
                db.seed.shop()
                val vats = db.seed.defaultVatRates()
                val tws = db.seed.tableSession("CSIG")
                val category = db.seed.category("CancelSig Cat")
                val product =
                    db.seed.createProduct(
                        categoryId = category.id,
                        productName = "CancelSig Product",
                        productNumber = "CSIG",
                        price = BigDecimal("4.0000"),
                    )
                val now = currentTimeStamp()
                db.fiscal.terminal(
                    deviceId = this@DsfinvkCancellationSignatureTest.deviceId,
                    clientId = "TERM-CSIG",
                    registeredAt = now,
                    lastSeenAt = now,
                )

                // The factory picks RealTseTransactionServiceImpl for SIMULATION, so signing actually
                // persists transactions instead of returning null (DISABLED is the default).
                runBlocking {
                    ShopConfigurationManager.setTseConfig(
                        TseConfigDto.TseConfig(
                            timeAdminPin = "12345",
                            mode = TseMode.SIMULATION,
                        ),
                    )
                }

                val itemIds =
                    run {
                        val session = tws.sessionId
                        db.seed.setSessionOwner(session, manager.id)
                        (1..3).map { n ->
                            db.fiscal.orderItem(
                                sessionId = session,
                                productId = product.id,
                                unitPrice = BigDecimal("4.00"),
                                finalPrice = BigDecimal("4.00"),
                                itemStatus = ItemStatus.OPEN,
                                vatId = vats.first(),
                                discount = BigDecimal.ONE,
                                customPrice = false,
                                takeAway = false,
                                transferred = false,
                                sideNotes = "line $n",
                            )
                        }
                    }

                runBlocking {
                    GlobalContext.get().get<OrderItemService>().cancelOrderItems(
                        item = itemIds,
                        employeeId = manager.id.toString(),
                        deviceId = deviceId,
                        reason = "M2 test",
                        sourceTableId = tws.tableId,
                    )
                }

                val cancellations =
                    itemIds.map { id ->
                        db.sql
                            .rows(
                                "SELECT t.transaction_number, c.batch_id FROM cancellation c LEFT JOIN tse_transaction t ON t.id = c.tse_transaction_id " +
                                    "WHERE c.order_item_id = ?",
                                id,
                            ).single()
                    }
                assertEquals(3, cancellations.size, "fixture sanity: three items were cancelled")

                val txNumbers = cancellations.map { it["transaction_number"] as Long? }
                assertTrue(
                    txNumbers.none { it == null },
                    "the cancel action must be signed; got $txNumbers",
                )
                assertEquals(
                    1,
                    txNumbers.toSet().size,
                    "one cancel action is ONE Vorgang, so it carries ONE signature — exactly as an " +
                        "order of N items does. Got $txNumbers",
                )

                val batchIds = cancellations.map { it["batch_id"] as String? }
                assertTrue(
                    batchIds.none { it == null },
                    "every row must carry the batch id the export groups on; got $batchIds",
                )
                assertEquals(
                    1,
                    batchIds.toSet().size,
                    "all rows from ONE cancel action must share ONE batch id, or the export splits " +
                        "them back into separate Vorgänge. Got $batchIds",
                )
            },
        ) { }

    /**
     * The signed payload must describe the WHOLE Vorgang — every line the exported Beleg carries —
     * or the signature cannot be recomputed from the Beleg's own data.
     */
    @Test
    fun `the signed payload covers every line of the Vorgang`() =
        testApp(
            engine = { db.engine },
            setupData = {
                val manager = db.seed.manager(employeeNumber = "CS_MG2", username = "cs_mg2")
                db.seed.shop()
                val vats = db.seed.defaultVatRates()
                val tws = db.seed.tableSession("CSIG2")
                val category = db.seed.category("CancelSig Cat2")
                val product =
                    db.seed.createProduct(
                        categoryId = category.id,
                        productName = "Eisbecher",
                        productNumber = "CSIG2",
                        price = BigDecimal("3.9900"),
                    )
                val now = currentTimeStamp()
                db.fiscal.terminal(
                    deviceId = this@DsfinvkCancellationSignatureTest.deviceId + "2",
                    clientId = "TERM-CSIG2",
                    registeredAt = now,
                    lastSeenAt = now,
                )
                runBlocking {
                    ShopConfigurationManager.setTseConfig(
                        TseConfigDto.TseConfig(
                            timeAdminPin = "12345",
                            mode = TseMode.SIMULATION,
                        ),
                    )
                }

                val itemIds =
                    run {
                        val session = tws.sessionId
                        db.seed.setSessionOwner(session, manager.id)
                        (1..2).map {
                            db.fiscal.orderItem(
                                sessionId = session,
                                productId = product.id,
                                unitPrice = BigDecimal("3.99"),
                                finalPrice = BigDecimal("3.99"),
                                itemStatus = ItemStatus.OPEN,
                                vatId = vats.first(),
                                discount = BigDecimal.ONE,
                                customPrice = false,
                                takeAway = false,
                                transferred = false,
                                sideNotes = null,
                            )
                        }
                    }

                runBlocking {
                    GlobalContext.get().get<OrderItemService>().cancelOrderItems(
                        item = itemIds,
                        employeeId = manager.id.toString(),
                        deviceId = deviceId + "2",
                        reason = "M2 payload test",
                        sourceTableId = tws.tableId,
                    )
                }

                val payloads =
                    itemIds.map { id ->
                        checkNotNull(
                            db.sql.string(
                                "SELECT t.process_data_hash FROM cancellation c JOIN tse_transaction t ON t.id = c.tse_transaction_id " +
                                    "WHERE c.order_item_id = ?",
                                id,
                            ),
                        )
                    }
                assertEquals(
                    1,
                    payloads.toSet().size,
                    "both lines belong to one Vorgang, so both rows point at the same signed payload",
                )
                // The two items are identical, so toGroupedOrderItemResponseDto collapses them into
                // one line with MENGE -2 — the reversal sign lives in MENGE (Anhang I p. 113/117).
                assertTrue(
                    payloads.first().startsWith("-2;"),
                    "the payload must describe the whole Vorgang; got: ${payloads.first()}",
                )
            },
        ) { }
}
