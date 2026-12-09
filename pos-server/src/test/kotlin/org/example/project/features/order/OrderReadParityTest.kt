package org.example.project.features.order

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.order.domain.models.NewItemExtra
import org.example.project.features.order.domain.repository.ItemTransferRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.money.Decimal
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.openSession
import org.example.project.testutils.seed.sales.TseTransactionRow
import org.example.project.testutils.seed.sales.historicCancellation
import org.example.project.testutils.seed.sales.historicItemTransfer
import org.example.project.testutils.seed.sales.historicOrder
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.tseTransactionRow
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The order and order-line reads answer, over HTTP through the production wiring (on TestDb since step 5 S4e; the seed writes its chosen times and shapes through the row builder), exactly the JSON the
 * Exposed entity reads answered. The literals were captured by running this test against the entity code (a
 * detached worktree at 8957ecd9e); they carry the ids a fresh database hands out to the seed ([SEED_IDS]).
 *
 * The seed: session A with two orders (the first TSE-signed, the second with a cancelled line and an option),
 * a line of the first order moved to session B (`ItemTransferRepository.insert`), a legacy single-item transfer back, a
 * transfer into a training session, two cancellations and a training one. Every list has a second row
 * inserted after the first, and the first row is updated afterwards, so on PostgreSQL an unordered read would
 * return them reversed; H2 returned the id order either way. The transfers are not in id order (the training
 * transfer is inserted before the legacy row back, as the entity seed once flushed them), so the transfer lists are ordered by time on every leg: today's
 * `sortedBy { transferTime }` and the new `transfer_time, id` order agree on them.
 *
 * A line moved to another session stays on its order: `GET /api/orders/by-table-session` lists it under the
 * order it was placed on, as the entity's `order.items` did.
 */
@Tag("testdb")
@DisplayName("Order and item reads answer what the entity reads answered")
class OrderReadParityTest {
    private data class Seed(
        val sessionA: Long,
        val sessionB: Long,
        val sessionTraining: Long,
        val order1: Long,
        val order2: Long,
        val items: List<Long>,
        val products: List<Long>,
        val option: Int,
        val cancellations: List<Long>,
        val transfers: List<Long>,
    )

    @Test
    fun `order and item reads answer the captured JSON`() {
        lateinit var seed: Seed
        testDbApp(setupData = { seed = it.seed.seed() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val reads =
                linkedMapOf(
                    "orders of A" to "/api/orders/by-table-session/${seed.sessionA}",
                    "items of A" to "/api/items/session/${seed.sessionA}",
                    "open items of A" to "/api/items/session/${seed.sessionA}?status=open",
                    "cancelled items of A" to "/api/items/session/${seed.sessionA}?status=CANCELLED",
                    "items of B" to "/api/items/session/${seed.sessionB}",
                    "cancellations" to "/api/items/cancellations?startDate=$FROM&endDate=$TO",
                    "transfers of A" to "/api/items/transfers/${seed.sessionA}",
                    "transfers of B" to "/api/items/transfers/${seed.sessionB}",
                    "transfers" to "/api/items/transfers?startDate=$FROM&endDate=$TO",
                )
            // The literals name the ids a fresh database hands out to this seed.
            assertEquals(SEED_IDS, seed)
            val actual = reads.mapValues { (_, path) -> client.read(token, path) }
            assertEquals(expected(), actual)
            // The JSON column decodes for both row shapes (list and legacy single id).
            val transfers = db.seed.read { db.seed.repository<ItemTransferRepository>().bySession(seed.sessionB) }
            assertEquals(listOf(listOf(seed.items[2]), listOf(seed.items[2])), transfers.map { it.itemIds })
        }
    }

    private suspend fun HttpClient.read(
        token: String,
        path: String,
    ): String {
        val response = get(path) { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status, path)
        return response.bodyAsText()
    }

    @Suppress("LongMethod") // one seed, read by every case
    private fun TestSeed.seed(): Seed {
        admin()
        val waiter = cashier(employeeNumber = "ORP_EMP", username = "orp_emp")
        val chef = cashier(employeeNumber = "ORP_CHF", username = "orp_chf")
        val vat = defaultVatRates().first()
        val category = category("ORP_Cat")
        val schnitzel = product(category.id, "ORP Schnitzel", "ORP_S", "12.5000")
        val pils = product(category.id, "ORP Pils", "ORP_P", "4.2000")
        val tableA = table("ORP_A")
        val tableB = table("ORP_B")
        val tableTraining = table("ORP_T")
        val sessionA = openSession(tableA.id, waiter.id)
        val sessionB = openSession(tableB.id, waiter.id)
        val sessionTraining = openSession(tableTraining.id, waiter.id, training = true)
        val signature =
            tseTransactionRow(
                TseTransactionRow(
                    serial = "0123456789ABCDEF",
                    number = 4711L,
                    processType = "Bestellung-V1",
                    mode = TseMode.NORMAL,
                    processDataHash = "1;\"ORP Schnitzel\";12.50",
                    signature = "MEUCIQDorp",
                    signatureCounter = 99L,
                    signatureAlgorithm = "ecdsa-plain-SHA256",
                    logTimeFormat = "unixTime",
                    publicKey = "BPUBorp",
                    clientId = "ORP-KASSE",
                    startTime = LocalDateTime(2031, 3, 1, 12, 0),
                    endTime = LocalDateTime(2031, 3, 1, 12, 0, 1),
                    tseTimestamp = 1_930_000_001L,
                    tseStartTimestamp = 1_930_000_000L,
                ),
            )

        fun order(
            number: String,
            time: LocalDateTime,
            total: String,
            tse: Long? = null,
        ) = historicOrder(
            sessionId = sessionA,
            employeeId = waiter.id,
            orderNumber = number,
            orderTime = time,
            orderTotal = total,
            tseTransactionId = tse,
            signingStatus = if (tse != null) TseSigningStatus.SIGNED else TseSigningStatus.PENDING,
        )
        val order1 = order("ORD-ORP-1", LocalDateTime(2031, 3, 1, 12, 0), "29.2000", tse = signature)
        val order2 = order("ORD-ORP-2", LocalDateTime(2031, 3, 1, 12, 30, 15, 123_000_000), "16.8000")

        fun line(
            order: Long?,
            product: Long,
            price: String,
            status: ItemStatus = ItemStatus.OPEN,
        ) = orderLine(sessionA, product, vat, price, status = status, orderId = order)
        val items =
            listOf(
                line(order1, schnitzel.id, "12.5000"),
                line(order1, schnitzel.id, "12.5000"),
                line(order1, pils.id, "4.2000"),
                line(order2, pils.id, "4.2000", ItemStatus.CANCELLED),
                line(order2, pils.id, "5.7000"),
                line(order2, schnitzel.id, "12.5000", ItemStatus.CANCELLED),
                line(null, pils.id, "4.2000", ItemStatus.PAID),
            )
        val option =
            write { repository<ProductExtrasRepository>().create(ProductExtrasChange("ORP Zitrone", null, null, Decimal.parse("1.5000"), true)).id }
        write {
            repository<OrderItemRepository>().insertExtras(
                listOf(NewItemExtra(items[4], option, "ORP Zitrone", Decimal.parse("1.5000"), "ORP Extras", null, 1)),
            )
        }
        // The first line of order 1 is updated last: behind the others in a PostgreSQL heap scan.
        rows.update("t_order_item", mapOf("side_notes" to "ORP first"), mapOf("id" to items[0]))
        rows.update("t_order_item", mapOf("table_session_id" to sessionB, "transferred" to true), mapOf("id" to items[2]))

        val cancellations =
            listOf(
                historicCancellation(items[3], "ORP wrong ${items[3]}", waiter.id, LocalDateTime(2031, 3, 1, 13, 0)),
                historicCancellation(items[5], "ORP wrong ${items[5]}", chef.id, LocalDateTime(2031, 3, 1, 13, 5)),
                historicCancellation(items[5], "ORP wrong ${items[5]}", waiter.id, LocalDateTime(2031, 3, 1, 13, 6), training = true),
            )
        rows.update("cancellation", mapOf("reason" to "ORP wrong ${items[3]}"), mapOf("id" to cancellations[0]))

        val outOfA =
            write {
                repository<ItemTransferRepository>().insert(
                    itemIds = listOf(items[2]),
                    fromSessionId = sessionA,
                    toSessionId = sessionB,
                    employeeId = waiter.id,
                    reason = "ORP moved",
                )
            }
        // Inserted after the training transfer, so the legacy row back has id 3, as the captured answers expect.
        val intoTraining =
            historicItemTransfer(
                employeeId = waiter.id,
                fromSessionId = sessionA,
                toSessionId = sessionTraining,
                transferTime = LocalDateTime(2031, 3, 1, 14, 20),
                reason = "ORP training",
                itemIds = listOf(items[0], items[1]),
            )
        val legacyBack =
            historicItemTransfer(
                employeeId = chef.id,
                fromSessionId = sessionB,
                toSessionId = sessionA,
                transferTime = LocalDateTime(2031, 3, 1, 14, 10),
                reason = null,
                itemId = items[2],
            )
        rows.update("item_transfer", mapOf("transfer_time" to LocalDateTime(2031, 3, 1, 14, 0)), mapOf("id" to outOfA))

        return Seed(
            sessionA = sessionA,
            sessionB = sessionB,
            sessionTraining = sessionTraining,
            order1 = order1,
            order2 = order2,
            items = items,
            products = listOf(schnitzel.id, pils.id),
            option = option,
            cancellations = cancellations,
            transfers = listOf(outOfA, legacyBack, intoTraining),
        )
    }

    /** The captured answers, keyed like the reads. */
    private fun expected(): Map<String, String> =
        linkedMapOf(
            "orders of A" to ORDERS_OF_A,
            "items of A" to ITEMS_OF_A,
            "open items of A" to OPEN_ITEMS_OF_A,
            "cancelled items of A" to CANCELLED_ITEMS_OF_A,
            "items of B" to ITEMS_OF_B,
            "cancellations" to CANCELLATIONS,
            "transfers of A" to TRANSFERS_OF_A,
            "transfers of B" to TRANSFERS_OF_B,
            "transfers" to TRANSFERS,
        )

    private companion object {
        val SEED_IDS =
            Seed(
                sessionA = 1,
                sessionB = 2,
                sessionTraining = 3,
                order1 = 1,
                order2 = 2,
                items = (1L..7L).toList(),
                products = listOf(1, 2),
                option = 1,
                cancellations = listOf(1, 2, 3),
                // The training transfer is inserted before the legacy row back, which has id 3.
                transfers = listOf(1, 3, 2),
            )

        const val FROM = "2031-03-01T00:00:00"
        const val TO = "2031-03-01T23:59:59"

        const val ORDERS_OF_A =
            """[{"orderId":1,"orderNumber":"ORD-ORP-1","employeeId":"ORP_EMP","tableNumber":"ORP_A","orderTime":"2031-03-01T12:00","orderTotal":"29.20","tseTransaction":"V0;ORP-KASSE;Bestellung-V1;1;\"ORP Schnitzel\";12.50;4711;99;2031-02-27T23:06:40.000Z;2031-02-27T23:06:41.000Z;ecdsa-plain-SHA256;unixTime;MEUCIQDorp;BPUBorp","orderItems":[{"orderItemIds":[1],"ordersId":[1],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":"ORP first","quantity":1,"extras":null},{"orderItemIds":[2],"ordersId":[1],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[3],"ordersId":[1],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":true,"sideNotes":null,"quantity":1,"extras":null}],"rotationShifted":false,"rotationOwner":null},{"orderId":2,"orderNumber":"ORD-ORP-2","employeeId":"ORP_EMP","tableNumber":"ORP_A","orderTime":"2031-03-01T12:30:15.123","orderTotal":"16.80","tseTransaction":null,"orderItems":[{"orderItemIds":[4],"ordersId":[2],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"CANCELLED","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[5],"ordersId":[2],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"5.70","finalPrice":"5.70","chargedUnitPrice":"5.7000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":[{"optionId":1,"name":"ORP Zitrone","priceDelta":"1.5000","groupName":"ORP Extras","groupId":null,"quantity":1}]},{"orderItemIds":[6],"ordersId":[2],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"CANCELLED","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}],"rotationShifted":false,"rotationOwner":null}]"""

        const val ITEMS_OF_A =
            """[{"orderItemIds":[1],"ordersId":[1],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":"ORP first","quantity":1,"extras":null},{"orderItemIds":[2],"ordersId":[1],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[4],"ordersId":[2],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"CANCELLED","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[5],"ordersId":[2],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"5.70","finalPrice":"5.70","chargedUnitPrice":"5.7000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":[{"optionId":1,"name":"ORP Zitrone","priceDelta":"1.5000","groupName":"ORP Extras","groupId":null,"quantity":1}]},{"orderItemIds":[6],"ordersId":[2],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"CANCELLED","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[7],"ordersId":[],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"PAID","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}]"""

        const val OPEN_ITEMS_OF_A =
            """[{"orderItemIds":[1],"ordersId":[1],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":"ORP first","quantity":1,"extras":null},{"orderItemIds":[2],"ordersId":[1],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[5],"ordersId":[2],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"5.70","finalPrice":"5.70","chargedUnitPrice":"5.7000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":[{"optionId":1,"name":"ORP Zitrone","priceDelta":"1.5000","groupName":"ORP Extras","groupId":null,"quantity":1}]}]"""

        const val CANCELLED_ITEMS_OF_A =
            """[{"orderItemIds":[4],"ordersId":[2],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"CANCELLED","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[6],"ordersId":[2],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"CANCELLED","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}]"""

        const val ITEMS_OF_B =
            """[{"orderItemIds":[3],"ordersId":[1],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":true,"sideNotes":null,"quantity":1,"extras":null}]"""

        const val CANCELLATIONS =
            """[{"cancellationId":1,"sessionId":1,"tableNumber":"ORP_A","orderItemId":{"orderItemIds":[4],"ordersId":[2],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"CANCELLED","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},"canceledAmount":"4.20","reason":"ORP wrong 4","employeeNumber":"ORP_EMP","createdAt":"2031-03-01T13:00"},{"cancellationId":2,"sessionId":1,"tableNumber":"ORP_A","orderItemId":{"orderItemIds":[6],"ordersId":[2],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"CANCELLED","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},"canceledAmount":"12.50","reason":"ORP wrong 6","employeeNumber":"ORP_CHF","createdAt":"2031-03-01T13:05"}]"""

        const val TRANSFERS_OF_A =
            """[{"transferId":1,"direction":"OUT","fromTableNumber":"ORP_A","toTableNumber":"ORP_B","employeeName":"ORP_EMP","transferTime":"2031-03-01T14:00","items":[{"orderItemIds":[3],"ordersId":[1],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":true,"sideNotes":null,"quantity":1,"extras":null}],"totalAmount":"4.20"},{"transferId":3,"direction":"IN","fromTableNumber":"ORP_B","toTableNumber":"ORP_A","employeeName":"ORP_CHF","transferTime":"2031-03-01T14:10","items":[{"orderItemIds":[3],"ordersId":[1],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":true,"sideNotes":null,"quantity":1,"extras":null}],"totalAmount":"4.20"},{"transferId":2,"direction":"OUT","fromTableNumber":"ORP_A","toTableNumber":"ORP_T","employeeName":"ORP_EMP","transferTime":"2031-03-01T14:20","items":[{"orderItemIds":[1],"ordersId":[1],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":"ORP first","quantity":1,"extras":null},{"orderItemIds":[2],"ordersId":[1],"product":{"productId":1,"productNumber":"ORP_S","productName":"ORP Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.50","finalPrice":"12.50","chargedUnitPrice":"12.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}],"totalAmount":"25.00"}]"""

        const val TRANSFERS_OF_B =
            """[{"transferId":1,"direction":"IN","fromTableNumber":"ORP_A","toTableNumber":"ORP_B","employeeName":"ORP_EMP","transferTime":"2031-03-01T14:00","items":[{"orderItemIds":[3],"ordersId":[1],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":true,"sideNotes":null,"quantity":1,"extras":null}],"totalAmount":"4.20"},{"transferId":3,"direction":"OUT","fromTableNumber":"ORP_B","toTableNumber":"ORP_A","employeeName":"ORP_CHF","transferTime":"2031-03-01T14:10","items":[{"orderItemIds":[3],"ordersId":[1],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":true,"sideNotes":null,"quantity":1,"extras":null}],"totalAmount":"4.20"}]"""

        const val TRANSFERS =
            """[{"transferId":1,"direction":"OUT","fromTableNumber":"ORP_A","toTableNumber":"ORP_B","employeeName":"ORP_EMP","transferTime":"2031-03-01T14:00","items":[{"orderItemIds":[3],"ordersId":[1],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":true,"sideNotes":null,"quantity":1,"extras":null}],"totalAmount":"4.20"},{"transferId":3,"direction":"OUT","fromTableNumber":"ORP_B","toTableNumber":"ORP_A","employeeName":"ORP_CHF","transferTime":"2031-03-01T14:10","items":[{"orderItemIds":[3],"ordersId":[1],"product":{"productId":2,"productNumber":"ORP_P","productName":"ORP Pils","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"4.20","finalPrice":"4.20","chargedUnitPrice":"4.2000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":true,"sideNotes":null,"quantity":1,"extras":null}],"totalAmount":"4.20"}]"""
    }
}
