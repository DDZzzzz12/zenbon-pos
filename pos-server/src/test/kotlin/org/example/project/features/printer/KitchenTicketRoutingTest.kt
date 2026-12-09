package org.example.project.features.printer

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.dto.setup.ShopHeaderData
import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.printer.domain.models.PrinterLocationChange
import org.example.project.features.printer.domain.models.PrinterSetupChange
import org.example.project.features.printer.domain.repository.PrinterLocationRepository
import org.example.project.features.printer.domain.service.PrinterService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An order's items reach exactly the active printer locations of their categories: category A routes to the active
 * location L1, category B to L1 and to the inactive L2, so the order prints once, on L1, carrying both items, with
 * L1's setup and language. Only the printer is replaced; the order service, repositories and database are real.
 */
@Tag("testdb")
@DisplayName("Kitchen ticket routing")
class KitchenTicketRoutingTest {
    private class Job(
        val order: OrderDto.OrderResponseDto,
        val printerId: Long?,
        val language: Language?,
    )

    /** Records every kitchen print; prints nothing. */
    private class RecordingPrinter : PrinterService {
        val jobs = ConcurrentLinkedQueue<Job>()
        val first = CountDownLatch(1)

        override suspend fun printOrder(
            order: OrderDto.OrderResponseDto,
            printerId: Long?,
            language: Language?,
            takeAway: Boolean,
        ): PrinterDto.PrintResponseDto {
            jobs.add(Job(order, printerId, language))
            first.countDown()
            return PrinterDto.PrintResponseDto(success = true, message = "recorded", timestamp = "now")
        }

        override suspend fun printBill(
            bill: BillDto.BillResponseDto,
            printedBy: String,
            printerId: Long?,
            bewirtungsbeleg: Boolean,
        ) = error("not printed in this test")

        override suspend fun printZBon(
            format: suspend () -> ByteArray,
            printerId: Long?,
        ) = error("not printed in this test")

        override suspend fun printReferencePrint(
            shopHeader: ShopHeaderData,
            tableNumber: String,
            employeeNumber: String,
            dateTime: String,
            items: List<OrderItemDto.OrderItemResponseDto>,
            printerId: Long?,
        ) = error("not printed in this test")

        override suspend fun testPrint(
            printerLocationId: Long,
            printedBy: String,
        ) = error("not printed in this test")
    }

    private fun setup(name: String) = PrinterSetupChange(PrinterType.NETWORK, name, "10.0.0.5", 9100, false, null)

    @Test
    fun `an order prints once on the active location shared by both categories`() {
        val printer = RecordingPrinter()
        var l1SetupId = 0L
        var productA = 0L
        var productB = 0L
        var managerId = ""
        lateinit var tws: SeededSession
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                seed.admin()
                seed.shop()
                managerId = seed.manager(employeeNumber = "KTR_MGR", username = "ktr_mgr").id.toString()
                tws = seed.tableWithSession("KTR_TBL")
                val catA = seed.category("KTR_A")
                val catB = seed.category("KTR_B")
                productA = seed.product(catA.id, "KTR_PA", "KTR_PA", "5.0000").id
                productB = seed.product(catB.id, "KTR_PB", "KTR_PB", "6.0000").id
                seed.defaultVatRates()
                val repository = seed.repository<PrinterLocationRepository>()
                // L2 is created first so it has the lower id: an unordered or inactive-blind routing would pick it up.
                val l2 =
                    seed.write {
                        repository.create(
                            PrinterLocationChange("KTR_L2", true, Language.GERMAN, BeepMode.DISABLED, setup("L2"), listOf(catB.id.toLong())),
                        )
                    }
                val l1 =
                    seed.write {
                        repository.create(
                            PrinterLocationChange(
                                "KTR_L1",
                                true,
                                Language.ENGLISH,
                                BeepMode.DISABLED,
                                setup("L1"),
                                listOf(catB.id.toLong(), catA.id.toLong()),
                            ),
                        )
                    }
                seed.write { repository.setActive(l2.id, false) }
                l1SetupId = l1.setup.id
                loadKoinModules(module { single<PrinterService> { printer } })
            },
        ) { client, db ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val enable =
                client.put("/api/v1/config/1/print-settings") {
                    bearerAuth(admin)
                    setBody(TextContent("""{"enabled": true}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.OK, enable.status, enable.bodyAsText())

            val deviceId = "ktr-device"
            db.seed.terminal(deviceId, "KTR-CLIENT")
            runBlocking {
                GlobalContext.get().get<OrderService>().createOrder(
                    request =
                        OrderDto.CreateOrderRequestDto(
                            tableInfoId = tws.sessionId,
                            tableId = tws.tableId,
                            orderItems =
                                listOf(productA, productB).map {
                                    OrderItemDto.CreateOrderItemRequestDto(productId = it, unitPrice = "5.0", quantity = 1, discount = 1.0)
                                },
                        ),
                    employeeId = managerId,
                    deviceId = deviceId,
                    actorCapabilities = emptySet(),
                )
            }

            assertTrue(printer.first.await(10, TimeUnit.SECONDS), "the kitchen ticket is printed")
            Thread.sleep(500) // a wrongly routed second job would arrive by now
            val jobs = printer.jobs.toList()
            assertEquals(1, jobs.size, "one job: only the active location prints")
            val job = jobs.single()
            assertEquals(l1SetupId, job.printerId)
            assertEquals(Language.ENGLISH, job.language)
            assertEquals(
                setOf(productA, productB),
                job.order.orderItems
                    .map { it.product.productId }
                    .toSet(),
            )
        }
    }
}
