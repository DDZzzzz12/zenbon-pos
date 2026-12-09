package org.example.project.features.order

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.example.project.core.auth.PriceAuthority
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.features.bill.domain.service.SaleSigningKind
import org.example.project.features.printer.domain.models.PrinterLocationChange
import org.example.project.features.printer.domain.models.PrinterSetupChange
import org.example.project.features.printer.domain.repository.PrinterLocationRepository
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.NewChoiceGroupOption
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.boolOrNull
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.sales.markDeposit
import org.example.project.testutils.seed.sales.pfandType
import org.example.project.testutils.seed.sales.updateProduct
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What `OrderService.createOrder` hands the TSE (the AVBestellung `processData`), answers and prints for the
 * order Review Focus 1 names: two custom-priced lines `16.9` and `16.90` (one Bestellzeile at the column scale),
 * a 15 % discount on two lines, the same option in two choice groups (two Bestellzeilen, kept apart by the group)
 * and a deposit line. A second order covers what moves the VAT class off A: take-away lines, DRINKS and RETAIL
 * articles, and a deposit whose PfandType carries class B next to one without a PfandType; a third is a training
 * order opening a free table. [PROCESS_DATA] (and its two siblings) is byte-identical to the payload the entity-based create signed; it must
 * never change. [RESPONSE] is the response with its ids replaced by their position, the date-bearing order
 * number and the clock masked. Each printer location gets one ticket with its own lines.
 *
 * The real service runs on TestDb (step 5 S4e); only the sale signing (a recorder) and the printer (a recorder) are replaced,
 * and printing is switched on.
 */
@Tag("testdb")
@DisplayName("createOrder signs, answers and prints the order it wrote (characterisation)")
class OrderSigningPayloadCharacterisationTest {
    private val deviceId = "payload-characterisation-device"

    private class Seed(
        val employeeId: String,
        val sessionId: Long,
        val tableId: Long,
        val schnitzel: Long,
        val pils: Long,
        val burger: Long,
        val pfand: Long,
        val salat: Long,
        val wein: Long,
        val kaffee: Long,
        val mehrweg: Long,
        val optionId: Int,
        val groups: List<Int>,
        val kitchen: Long,
        val bar: Long,
    )

    private fun TestSeed.seed(): Seed {
        val manager = manager(employeeNumber = "PC_MGR", username = "pc_mgr")
        defaultVatRates()
        fiscalTerminal(deviceId, "TERM-PC")
        val tws = tableWithSession("PC1")
        val food = category("PC_Food")
        val drinks = category("PC_Drinks")
        val schnitzel = product(food.id, "Schnitzel", "PC_S", "16.9000")
        val pils = product(drinks.id, "Pils \"hell\"", "PC_P", "10.0000")
        val burger = product(food.id, "Burger", "PC_B", "12.0000")
        val pfand = product(food.id, "Pfand 0,25", "PC_D", "0.2500")
        val salat = product(food.id, "Salat", "PC_SA", "8.5000")
        val wein = product(drinks.id, "Wein", "PC_W", "6.0000", productType = ProductType.DRINKS)
        val kaffee = product(food.id, "Kaffeebohnen", "PC_K", "9.9000", productType = ProductType.RETAIL)
        val mehrweg = product(food.id, "Pfand Mehrweg", "PC_M", "0.1500")
        markDeposit(pfand.id)
        // A deposit whose PfandType carries its own VAT class (the reduced rate of its main product).
        val reducedPfand = pfandType("Mehrweg 7", "0.1500", "B")
        updateProduct(mehrweg.id) { it.copy(pfandTypeId = reducedPfand) }
        markDeposit(mehrweg.id)
        val (optionId, groups) =
            write {
                val choiceGroups = repository<ChoiceGroupRepository>()
                val option = repository<ProductExtrasRepository>().create(ProductExtrasChange("Cheese", null, null, Decimal.parse("1.5000"), true))
                val groups =
                    List(2) {
                        val group = choiceGroups.create(ChoiceGroupChange("Toppings", null, null, minSelections = 0, maxSelections = 1, isActive = true))
                        choiceGroups.replaceOptions(group.id, listOf(NewChoiceGroupOption(option.id, Decimal.parse("1.5000"), 0, false)))
                        group.id
                    }
                repository<ProductChoiceGroupRepository>().replaceForProduct(burger.id, groups)
                option.id to groups
            }
        val (kitchen, bar) =
            write {
                val locations = repository<PrinterLocationRepository>()

                fun location(
                    name: String,
                    categoryId: Int,
                ) = locations
                    .create(
                        PrinterLocationChange(
                            printerLocation = name,
                            printBill = false,
                            language = Language.GERMAN,
                            beepMode = BeepMode.DISABLED,
                            setup = PrinterSetupChange(PrinterType.NETWORK, name, "127.0.0.1", 9100, false, null),
                            categoryIds = listOf(categoryId.toLong()),
                        ),
                    ).setup.id
                location("PC_KITCHEN", food.id) to location("PC_BAR", drinks.id)
            }
        return Seed(
            employeeId = manager.id.toString(),
            sessionId = tws.sessionId,
            tableId = tws.tableId,
            schnitzel = schnitzel.id,
            pils = pils.id,
            burger = burger.id,
            pfand = pfand.id,
            salat = salat.id,
            wein = wein.id,
            kaffee = kaffee.id,
            mehrweg = mehrweg.id,
            optionId = optionId,
            groups = groups,
            kitchen = kitchen,
            bar = bar,
        )
    }

    private fun request(seed: Seed): OrderDto.CreateOrderRequestDto {
        fun cheese(group: Int) = listOf(OrderItemDto.SelectedOptionRequestDto(optionId = seed.optionId, groupId = group, quantity = 1))
        return OrderDto.CreateOrderRequestDto(
            tableInfoId = seed.sessionId,
            tableId = seed.tableId,
            orderItems =
                listOf(
                    OrderItemDto.CreateOrderItemRequestDto(productId = seed.schnitzel, unitPrice = "16.9", customPrice = true),
                    OrderItemDto.CreateOrderItemRequestDto(productId = seed.schnitzel, unitPrice = "16.90", customPrice = true),
                    OrderItemDto.CreateOrderItemRequestDto(productId = seed.pils, unitPrice = "10.00", quantity = 2, discount = 0.85),
                    OrderItemDto.CreateOrderItemRequestDto(productId = seed.burger, unitPrice = "12.00", selections = cheese(seed.groups[0])),
                    OrderItemDto.CreateOrderItemRequestDto(productId = seed.burger, unitPrice = "12.00", selections = cheese(seed.groups[1])),
                    OrderItemDto.CreateOrderItemRequestDto(productId = seed.pfand, unitPrice = "0.25"),
                ),
        )
    }

    @Test
    fun `the order signs today's AVBestellung payload, answers today's response and prints one ticket per location`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed.seed()
                val signing = RecordingSaleSigning(GlobalContext.get().get())
                val printer = RecordingOrderPrinter(GlobalContext.get().get())
                val service = OrderServiceRig.orderService(signing = signing, printer = printer, config = PrintingEnabledConfig)

                val response =
                    runBlocking {
                        service.createOrder(
                            request = request(seed),
                            employeeId = seed.employeeId,
                            deviceId = deviceId,
                            actorCapabilities = setOf(PriceAuthority.CUSTOM_PRICE_AUTHORITY),
                        )
                    }

                val signed = signing.requests.single()
                assertEquals(PROCESS_DATA, signed.processData, "the AVBestellung payload must stay byte-identical")
                assertEquals(SaleSigningKind.ORDER, signed.kind)
                assertEquals(TseEntityType.ORDER, signed.entityType)
                assertEquals("TERM-PC", signed.clientId)
                assertEquals(response.orderId.toString(), signed.referenceId)

                val ids = Ids(seed, response)
                runBlocking { withTimeout(10_000) { while (printer.tickets.size < 2) delay(20) } }
                val tickets = printer.tickets.associateBy { it.printerId }
                assertEquals(RESPONSE, ids.encode(response))
                assertEquals(setOf(seed.kitchen, seed.bar), tickets.keys, "one ticket per printer location")
                assertEquals(KITCHEN_TICKET, ids.encode(tickets.getValue(seed.kitchen).order))
                assertEquals(BAR_TICKET, ids.encode(tickets.getValue(seed.bar).order))
            },
        ) { _, _ -> }

    @Test
    fun `take-away, non-FOOD and PfandType-backed deposit lines sign today's payload and answer today's response`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed.seed()
                val signing = RecordingSaleSigning(GlobalContext.get().get())
                val service = OrderServiceRig.orderService(signing = signing)
                val request =
                    OrderDto.CreateOrderRequestDto(
                        tableInfoId = seed.sessionId,
                        tableId = seed.tableId,
                        orderItems =
                            listOf(
                                OrderItemDto.CreateOrderItemRequestDto(productId = seed.salat, unitPrice = "8.50", takeAway = true),
                                OrderItemDto.CreateOrderItemRequestDto(productId = seed.salat, unitPrice = "8.50"),
                                OrderItemDto.CreateOrderItemRequestDto(productId = seed.wein, unitPrice = "6.00", quantity = 2),
                                OrderItemDto.CreateOrderItemRequestDto(productId = seed.wein, unitPrice = "6.00", takeAway = true),
                                OrderItemDto.CreateOrderItemRequestDto(productId = seed.kaffee, unitPrice = "9.90", takeAway = true),
                                OrderItemDto.CreateOrderItemRequestDto(productId = seed.mehrweg, unitPrice = "0.15", quantity = 2),
                                OrderItemDto.CreateOrderItemRequestDto(productId = seed.pfand, unitPrice = "0.25"),
                            ),
                    )

                val response = runBlocking { service.createOrder(request, seed.employeeId, deviceId, actorCapabilities = emptySet()) }

                val signed = signing.requests.single()
                val ids = Ids(seed, response)
                assertEquals(MIXED_PROCESS_DATA, signed.processData, "the AVBestellung payload must stay byte-identical")
                assertEquals(MIXED_RESPONSE, ids.encode(response))
            },
        ) { _, _ -> }

    @Test
    fun `a training order opening a free table signs today's payload and answers today's response`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed.seed()
                db.seed.setRoundRobinAssignment(false)
                val trainee = db.seed.employee(EmployeeRole.CASHIER, "PC_TRN", "pc_trn", trainingMode = true)
                val tableId = db.seed.table("PC_TRAIN").id
                val signing = RecordingSaleSigning(GlobalContext.get().get())
                val service = OrderServiceRig.orderService(signing = signing)
                val request =
                    OrderDto.CreateOrderRequestDto(
                        tableInfoId = 0L,
                        tableId = tableId,
                        orderItems =
                            listOf(
                                OrderItemDto.CreateOrderItemRequestDto(productId = seed.schnitzel, unitPrice = "16.90"),
                                OrderItemDto.CreateOrderItemRequestDto(productId = seed.wein, unitPrice = "6.00", takeAway = true),
                            ),
                    )

                val response = runBlocking { service.createOrder(request, trainee.id.toString(), deviceId, actorCapabilities = emptySet()) }

                val signed = signing.requests.single()
                val ids = Ids(seed, response)
                assertEquals(TRAINING_PROCESS_DATA, signed.processData, "the AVBestellung payload must stay byte-identical")
                assertEquals(TRAINING_RESPONSE, ids.encode(response))
                val order =
                    db.sql
                        .rows(
                            "SELECT o.is_training AS order_training, s.is_training AS session_training FROM t_order o " +
                                "JOIN table_session s ON s.table_session_id = o.table_session_id WHERE o.id = ?",
                            response.orderId,
                        ).single()
                assertTrue(order.boolOrNull("order_training") == true, "the order is a training order")
                assertTrue(order.boolOrNull("session_training") == true, "on the training session it opened")
            },
        ) { _, _ -> }

    /** Replaces the database's ids in a response by their position in the seed, and masks the clock and the date. */
    private class Ids(
        private val seed: Seed,
        private val response: OrderDto.OrderResponseDto,
    ) {
        private val itemIds = response.orderItems.flatMap { it.orderItemIds }.sorted()
        private val products = listOf(seed.schnitzel, seed.pils, seed.burger, seed.pfand, seed.salat, seed.wein, seed.kaffee, seed.mehrweg)

        fun encode(order: OrderDto.OrderResponseDto): String =
            JSON.encodeToString(
                OrderDto.OrderResponseDto.serializer(),
                order.copy(
                    orderId = 0,
                    orderNumber = order.orderNumber.substringBefore('-') + "-<date>-" + order.orderNumber.substringAfterLast('-'),
                    orderTime = "<now>",
                    orderItems =
                        order.orderItems.map { dto ->
                            dto.copy(
                                orderItemIds = dto.orderItemIds.map { itemIds.indexOf(it).toLong() },
                                ordersId = dto.ordersId.map { if (it == response.orderId) 0L else -1L }.toSet(),
                                product = dto.product.copy(productId = products.indexOf(dto.product.productId).toLong()),
                                extras =
                                    dto.extras?.map { option ->
                                        option.copy(
                                            optionId = option.optionId?.let { if (it == seed.optionId) 0 else -1 },
                                            groupId = option.groupId?.let(seed.groups::indexOf),
                                        )
                                    },
                            )
                        },
                ),
            )
    }

    private companion object {
        val JSON = Json { encodeDefaults = true }

        const val PROCESS_DATA =
            "2;\"Schnitzel\";16.90\r" +
                "2;\"Pils \"\"hell\"\"\";8.50\r" +
                "1;\"Burger\";13.50\r" +
                "1;\"Burger\";13.50\r" +
                "1;\"Pfand 0,25\";0.25"

        const val MIXED_PROCESS_DATA =
            "1;\"Salat\";8.50\r1;\"Salat\";8.50\r2;\"Wein\";6.00\r1;\"Wein\";6.00\r1;\"Kaffeebohnen\";9.90\r2;\"Pfand Mehrweg\";0.15\r1;\"Pfand 0,25\";0.25"
        const val MIXED_RESPONSE =
            """{"orderId":0,"orderNumber":"ORD-<date>-1","employeeId":"PC_MGR","tableNumber":"PC1","orderTime":"<now>","orderTotal":"45.45","tseTransaction":null,"orderItems":[{"orderItemIds":[0],"ordersId":[0],"product":{"productId":4,"productNumber":"PC_SA","productName":"Salat","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"8.50","finalPrice":"8.50","chargedUnitPrice":"8.5000","itemStatus":"OPEN","vatClass":"B","vatRate":"0.07","customPrice":false,"discount":1.0,"takeAway":true,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[1],"ordersId":[0],"product":{"productId":4,"productNumber":"PC_SA","productName":"Salat","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"8.50","finalPrice":"8.50","chargedUnitPrice":"8.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[2,3],"ordersId":[0],"product":{"productId":5,"productNumber":"PC_W","productName":"Wein","en":null,"ch":null,"productType":"DRINKS"},"unitPrice":"6.00","finalPrice":"12.00","chargedUnitPrice":"6.0000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":2,"extras":null},{"orderItemIds":[4],"ordersId":[0],"product":{"productId":5,"productNumber":"PC_W","productName":"Wein","en":null,"ch":null,"productType":"DRINKS"},"unitPrice":"6.00","finalPrice":"6.00","chargedUnitPrice":"6.0000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":true,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[5],"ordersId":[0],"product":{"productId":6,"productNumber":"PC_K","productName":"Kaffeebohnen","en":null,"ch":null,"productType":"RETAIL"},"unitPrice":"9.90","finalPrice":"9.90","chargedUnitPrice":"9.9000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":true,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[6,7],"ordersId":[0],"product":{"productId":7,"productNumber":"PC_M","productName":"Pfand Mehrweg","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"0.15","finalPrice":"0.30","chargedUnitPrice":"0.1500","itemStatus":"OPEN","vatClass":"B","vatRate":"0.07","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":2,"extras":null},{"orderItemIds":[8],"ordersId":[0],"product":{"productId":3,"productNumber":"PC_D","productName":"Pfand 0,25","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"0.25","finalPrice":"0.25","chargedUnitPrice":"0.2500","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}],"rotationShifted":false,"rotationOwner":null}"""
        const val TRAINING_PROCESS_DATA =
            "1;\"Schnitzel\";16.90\r1;\"Wein\";6.00"
        const val TRAINING_RESPONSE =
            """{"orderId":0,"orderNumber":"ORD-<date>-1","employeeId":"PC_TRN","tableNumber":"PC_TRAIN","orderTime":"<now>","orderTotal":"22.90","tseTransaction":null,"orderItems":[{"orderItemIds":[0],"ordersId":[0],"product":{"productId":0,"productNumber":"PC_S","productName":"Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"16.90","finalPrice":"16.90","chargedUnitPrice":"16.9000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[1],"ordersId":[0],"product":{"productId":5,"productNumber":"PC_W","productName":"Wein","en":null,"ch":null,"productType":"DRINKS"},"unitPrice":"6.00","finalPrice":"6.00","chargedUnitPrice":"6.0000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":true,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}],"rotationShifted":false,"rotationOwner":null}"""

        const val RESPONSE =
            """{"orderId":0,"orderNumber":"ORD-<date>-1","employeeId":"PC_MGR","tableNumber":"PC1","orderTime":"<now>","orderTotal":"78.05","tseTransaction":null,"orderItems":[{"orderItemIds":[0,1],"ordersId":[0],"product":{"productId":0,"productNumber":"PC_S","productName":"Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"16.90","finalPrice":"33.80","chargedUnitPrice":"16.9000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":true,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":2,"extras":null},{"orderItemIds":[2,3],"ordersId":[0],"product":{"productId":1,"productNumber":"PC_P","productName":"Pils \"hell\"","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"10.00","finalPrice":"17.00","chargedUnitPrice":"8.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":0.85,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":2,"extras":null},{"orderItemIds":[4],"ordersId":[0],"product":{"productId":2,"productNumber":"PC_B","productName":"Burger","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.00","finalPrice":"13.50","chargedUnitPrice":"13.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":[{"optionId":0,"name":"Cheese","priceDelta":"1.5000","groupName":"Toppings","groupId":0,"quantity":1}]},{"orderItemIds":[5],"ordersId":[0],"product":{"productId":2,"productNumber":"PC_B","productName":"Burger","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.00","finalPrice":"13.50","chargedUnitPrice":"13.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":[{"optionId":0,"name":"Cheese","priceDelta":"1.5000","groupName":"Toppings","groupId":1,"quantity":1}]},{"orderItemIds":[6],"ordersId":[0],"product":{"productId":3,"productNumber":"PC_D","productName":"Pfand 0,25","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"0.25","finalPrice":"0.25","chargedUnitPrice":"0.2500","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}],"rotationShifted":false,"rotationOwner":null}"""
        const val KITCHEN_TICKET =
            """{"orderId":0,"orderNumber":"ORD-<date>-1","employeeId":"PC_MGR","tableNumber":"PC1","orderTime":"<now>","orderTotal":"78.05","tseTransaction":null,"orderItems":[{"orderItemIds":[0,1],"ordersId":[0],"product":{"productId":0,"productNumber":"PC_S","productName":"Schnitzel","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"16.90","finalPrice":"33.80","chargedUnitPrice":"16.9000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":true,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":2,"extras":null},{"orderItemIds":[4],"ordersId":[0],"product":{"productId":2,"productNumber":"PC_B","productName":"Burger","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.00","finalPrice":"13.50","chargedUnitPrice":"13.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":[{"optionId":0,"name":"Cheese","priceDelta":"1.5000","groupName":"Toppings","groupId":0,"quantity":1}]},{"orderItemIds":[5],"ordersId":[0],"product":{"productId":2,"productNumber":"PC_B","productName":"Burger","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.00","finalPrice":"13.50","chargedUnitPrice":"13.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":[{"optionId":0,"name":"Cheese","priceDelta":"1.5000","groupName":"Toppings","groupId":1,"quantity":1}]},{"orderItemIds":[6],"ordersId":[0],"product":{"productId":3,"productNumber":"PC_D","productName":"Pfand 0,25","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"0.25","finalPrice":"0.25","chargedUnitPrice":"0.2500","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}],"rotationShifted":false,"rotationOwner":null}"""
        const val BAR_TICKET =
            """{"orderId":0,"orderNumber":"ORD-<date>-1","employeeId":"PC_MGR","tableNumber":"PC1","orderTime":"<now>","orderTotal":"78.05","tseTransaction":null,"orderItems":[{"orderItemIds":[2,3],"ordersId":[0],"product":{"productId":1,"productNumber":"PC_P","productName":"Pils \"hell\"","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"10.00","finalPrice":"17.00","chargedUnitPrice":"8.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":0.85,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":2,"extras":null}],"rotationShifted":false,"rotationOwner":null}"""
    }
}
