package org.example.project.features.salesinvoice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.domain.dto.tse.TseSigningNoteDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.bill.domain.service.SaleSigningAttempt
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.domain.service.SaleSigningRequest
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.infrastructure.di.httpClientModule
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.infrastructure.di.servicesModule
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.fiscal.tseTransactionRow
import org.example.project.testutils.seed.invoicing.fiscalRegisteredTerminal
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.sales.receivablePaymentType
import org.example.project.testutils.seed.setTseMode
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The till clearing bill is a Kassenbeleg signed after its transaction committed. What the signing returned must reach
 * the clearing bill whatever happens to the caller meanwhile: a till request cancelled right after
 * `SaleSigningGateway.attempt` returns still links the signed TSE transaction and stamps SIGNED, and the cancellation
 * still reaches the caller. Before, the outcome was written in a plain transaction after the attempt, which a
 * cancelled caller never opened: the bill stayed PENDING without a transaction, exactly what `TsePendingSweeper` picks
 * up and signs a second time. The service comes from the production Koin modules; only the signing gateway is replaced.
 *
 * On TestDb since step 5 S4j: the isolated Koin is wired on the test's engine (`reposModuleOn`), the gateway's TSE row
 * is a row-builder write read back as a record, the bills are read with plain SQL, and both Koins archive into temp
 * storage directories.
 */
@Tag("testdb")
@DisplayName("settleAtTill records the clearing bill's signing outcome after the caller is cancelled")
class ClearingBillSigningCancellationTest {
    private val deviceId = "clearing-cancel-device"

    @AfterEach
    fun reset() = BillNumberTracker.clearAll()

    /** Answers both `attempt` overloads with [answer]; the till sale before the clearing is left unsigned. */
    private class CancellingGateway(
        private val answer: suspend (SaleSigningRequest) -> SaleSigningAttempt,
    ) : SaleSigningGateway {
        override suspend fun attempt(request: SaleSigningRequest): SaleSigningAttempt = answer(request)

        override suspend fun attempt(
            request: SaleSigningRequest,
            mode: TseMode,
            failureBehavior: TseFailureBehavior,
        ): SaleSigningAttempt = answer(request)

        override suspend fun enqueue(
            request: SaleSigningRequest,
            attempt: SaleSigningAttempt,
        ): Unit = error("nothing is queued here")

        override fun signingNoteFor(
            entityType: TseEntityType,
            referenceId: String,
        ): TseSigningNoteDto? = null
    }

    private class Receivable(
        val invoiceId: Long,
        val employeeId: java.util.UUID,
        val cashTypeId: Long,
    )

    @Test
    fun `a caller cancelled after the clearing bill's signing still gets the signature linked, and sees the cancellation`() =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, scope ->
            db = scope
            var caller: Job? = null
            var signedId = 0L
            val gateway =
                CancellingGateway { request ->
                    val clearing = caller ?: return@CancellingGateway UNSIGNED
                    val txId =
                        db.seed.tseTransactionRow(
                            serial = "SIM-CBSC",
                            transactionNumber = 61L,
                            processType = "Kassenbeleg-V1",
                            tseMode = TseMode.SIMULATION,
                            referenceId = request.referenceId,
                            entityType = request.entityType.name,
                            startTime = currentTimeStamp(),
                            endTime = currentTimeStamp(),
                        )
                    val tx = db.seed.read { TseTransactionRepositoryImpl(db.engine).findById(txId)!! }
                    signedId = tx.id
                    clearing.cancel()
                    SaleSigningAttempt(tx, TseSigningStatus.SIGNED, enqueue = false, rethrow = null, lateReason = null, lateReasonText = null)
                }
            val storage = Files.createTempDirectory("clearing-cancel-storage").toFile()
            val koin = isolatedKoin(gateway, storage)
            try {
                val receivable = seedReceivable(koin)
                val invoices = koin.get<SalesInvoiceService>()

                val failure =
                    runBlocking {
                        val call =
                            async(start = CoroutineStart.LAZY) {
                                invoices.settleAtTill(
                                    invoiceId = receivable.invoiceId,
                                    request = SalesInvoiceDto.SettleAtTillRequestDto(receivable.cashTypeId, "80.00"),
                                    employeeId = receivable.employeeId,
                                    deviceId = deviceId,
                                )
                            }
                        caller = call
                        call.start()
                        runCatching { call.await() }.exceptionOrNull()
                    }

                assertTrue(failure is CancellationException, "the cancellation reaches the caller; got $failure")
                val clearing =
                    db.sql.rows("SELECT tse_transaction_id, tse_signing_status FROM bill WHERE clears_sales_invoice_id = ?", receivable.invoiceId).single()
                assertEquals(signedId, (clearing["tse_transaction_id"] as Number?)?.toLong(), "the signed TSE transaction is linked")
                assertEquals(TseSigningStatus.SIGNED.name, clearing["tse_signing_status"])
                assertEquals(emptyList(), sweeperCandidates(), "the sweeper finds nothing to sign a second time")
            } finally {
                koin.close()
                storage.deleteRecursively()
            }
        }

    /** `TsePendingSweeper.sweep`'s candidate predicate, without its grace period: a PENDING, unlinked forward sale. */
    private fun sweeperCandidates(): List<Long> =
        db.sql.longs(
            "SELECT id FROM bill WHERE tse_signing_status = ? AND tse_transaction_id IS NULL AND deleted_bill_id IS NULL ORDER BY id",
            TseSigningStatus.PENDING,
        )

    private lateinit var db: TestDbScope

    /** An ISSUED, fully-open 80.00 POS_RECEIVABLE invoice, built on the real path with the sale left unsigned. */
    private suspend fun seedReceivable(koin: Koin): Receivable {
        val seed = db.seed
        seed.setTseMode(TseMode.SIMULATION)
        val admin = seed.admin(employeeNumber = "CBSC_A", username = "cbsc_a")
        val transfer = seed.receivablePaymentType("Ueberweisung_CBSC")
        val cash = seed.paymentType("Bar_CBSC", isCash = true)
        val vat19 = seed.defaultVatRates().first()
        seed.fiscalRegisteredTerminal(deviceId = deviceId, clientId = "TERM-CBSC")
        val tws = seed.tableWithSession("CBSC_1", owner = admin.id)
        val category = seed.category("CBSC Cat")
        val product = seed.createProduct(category.id, "CBSC Product", "CBSC_1", BigDecimal("80.0000"))
        val itemId = seed.orderItem(tws.sessionId, product.id, "80.00", vat19)
        val billId =
            koin
                .get<BillService>()
                .createBill(
                    employeeId = admin.id.toString(),
                    deviceId = deviceId,
                    request =
                        BillDto.CreateBillRequestDto(
                            tableSessionId = tws.sessionId,
                            orderItems = listOf(itemId),
                            billAmount = "80.00",
                            tips = "0.00",
                            payments = listOf(PaymentDto.PaymentRequest("80.00", transfer)),
                        ),
                ).billId
        val invoices = koin.get<SalesInvoiceService>()
        val buyer = InvoiceBuyer(name = "Catering Nord GmbH", street = "Hafenweg 3", zip = "20457", city = "Hamburg")
        val draftId = invoices.createFromBill(billId, buyer, createdBy = null).id
        invoices.issue(draftId, issuedBy = admin.id)
        return Receivable(draftId, admin.id, cash.id)
    }

    private fun isolatedKoin(
        gateway: SaleSigningGateway,
        storage: File,
    ): Koin {
        val config =
            object : IShopConfigurationManager by ShopConfigurationManager {
                override suspend fun getDocumentStoragePath(): String = storage.absolutePath
            }
        return koinApplication(createEagerInstances = false) {
            allowOverride(true)
            modules(
                serializationModule,
                httpClientModule,
                reposModuleOn { db.engine },
                servicesModule,
                module {
                    single<SaleSigningGateway> { gateway }
                    single<IShopConfigurationManager> { config }
                },
            )
        }.koin
    }

    private companion object {
        val UNSIGNED =
            SaleSigningAttempt(
                transaction = null,
                status = TseSigningStatus.DISABLED,
                enqueue = false,
                rethrow = null,
                lateReason = null,
                lateReasonText = null,
            )
    }
}
