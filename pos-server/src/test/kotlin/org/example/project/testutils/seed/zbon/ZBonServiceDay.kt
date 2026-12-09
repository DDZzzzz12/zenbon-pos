package org.example.project.testutils.seed.zbon

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.zBon.data.service.ZBonServiceImpl
import org.example.project.infrastructure.di.httpClientModule
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.infrastructure.di.servicesModule
import org.example.project.testutils.seed.EngineEigenbelegPdf
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.utils.formatter.currentTimeStamp
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.util.UUID

/**
 * The hand-wired Z-Bon closing day of `ZBonAggregateUnsignedTest` and `ZBonCloseFromAnywhereTest` on TestDb (step 5
 * S4m): the app graph's Koin on this day's engine (`reposModuleOn { db.engine }`; `ShopConfigurationManager` reads
 * through it), the TSE in NORMAL mode with every `quickSign` captured in [signed], and a [ZBonServiceImpl] built by
 * hand ([zBonService]) whose closing signer is [capturingSignProvider] and whose PDF service records the in-closing
 * Eigenbelege ([pdfStub]); every other port is [bestEffort], as the H2 tests' `bestEffortProxy`.
 *
 * The day, as both H2 tests seeded it: a shop, an admin, VAT A/B, a `Cash` and a `Card` tender, a fiscal till
 * [deviceId] / `client-1`, one completed session on table `ZBAGG` and two bills on it, `ZBAGG-1` 119.00 cash at 19 %
 * and `ZBAGG-2` 107.00 card at 7 %. With [namedTill] the till also carries name `Kasse 1`, role CASHIER and the shop
 * (as `ZBonCloseFromAnywhereTest` wrote it); otherwise those stay at the column defaults.
 *
 * [open] in `@BeforeEach`, [close] in `@AfterEach`.
 */
class ZBonServiceDay(
    val deviceId: String = "test-device",
    private val namedTill: Boolean = true,
) {
    lateinit var db: TestDbScope
        private set
    lateinit var service: ZBonServiceImpl
        private set
    lateinit var admin: UUID
        private set
    var shop = 0L
        private set
    lateinit var vats: List<String>
        private set
    var cashBillId = 0L
        private set
    var sessionId = 0L
        private set

    /** Every (processType, processData, clientId) handed to the TSE, in signing order. */
    val signed = mutableListOf<Triple<String, String, String>>()

    private var docCounter = 0

    fun open() {
        db = TestDbScope.open()
        GlobalContext.getOrNull()?.let { GlobalContext.stopKoin() }
        startKoin { modules(serializationModule, httpClientModule, reposModuleOn { db.engine }, servicesModule) }
        signed.clear()

        val seed = db.seed
        shop = seed.shop().shopId
        admin = seed.admin().id
        vats = seed.defaultVatRates()
        val cash = seed.paymentType(name = "Cash", isCash = true).id
        val card = seed.paymentType(name = "Card", isCash = false).id
        val tws = seed.tableWithSession("ZBAGG")
        sessionId = tws.sessionId

        // TseServiceFactory reads the GLOBAL ShopConfigurationManager singleton, so the real signing
        // path is only reachable by mutating the singleton. Reset in close().
        runBlocking { ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.NORMAL, timeAdminPin = "12345")) }

        val kassenbuchFactory =
            TseServiceFactory(
                tseSignClient = bestEffort(),
                signer = seed.tseVorgangSigner(bestEffort(), TseTransactionRepositoryImpl(db.engine), bestEffort()),
            )
        val closingFactory =
            TseServiceFactory(
                tseSignClient = capturingSignProvider,
                signer = seed.tseVorgangSigner(capturingSignProvider, TseTransactionRepositoryImpl(db.engine), bestEffort()),
            )
        service =
            seed.zBonService(
                ZBonServicePorts(
                    configManager = ShopConfigurationManager,
                    tseServiceFactory = closingFactory,
                    kassenbuchTseServiceFactory = kassenbuchFactory,
                    tseSigningQueueService = bestEffort(),
                    pdfGenerationService = pdfStub(),
                    documentManagementService = bestEffort(),
                    favouriteProductService = bestEffort(),
                    cardTerminalService = bestEffort(),
                    cardSettlementService = bestEffort(),
                ),
            )

        val now = currentTimeStamp()
        if (namedTill) {
            db.fiscalRows.terminal(
                clientId = "client-1",
                deviceId = deviceId,
                name = "Kasse 1",
                fiscal = true,
                role = TerminalRole.CASHIER.name,
                shopId = shop,
                tseClientRegistered = true,
                isActive = true,
                registeredAt = now,
            )
        } else {
            db.fiscalRows.terminal(clientId = "client-1", deviceId = deviceId, tseClientRegistered = true, isActive = true, registeredAt = now)
        }

        // Close the session and free the table so the Z-Bon session/table gate passes.
        seed.completeAndFree(tws)

        // One cash bill and one card bill: revenue in two VAT groups plus a NON_CASH_PAYMENT
        // tender line, i.e. the exact aggregate shape the Kassenbeleg-V1 branch used to bucket.
        val cashBill = bill("ZBAGG-1", "119.00")
        val cardBill = bill("ZBAGG-2", "107.00")
        cashBillId = cashBill
        db.fiscalRows.billVatDetail(cashBill, vats[0], BigDecimal("19.00"), BigDecimal("100.00"), BigDecimal("119.00"))
        db.fiscalRows.billVatDetail(cardBill, vats[1], BigDecimal("7.00"), BigDecimal("100.00"), BigDecimal("107.00"))
        pay(cashBill, cash, "119.00")
        pay(cardBill, card, "107.00")
    }

    fun close() {
        try {
            runCatching { db.seed.deleteSetting(shop, ConfigKey.CASH_BOOK_TRANSFER_TARGET) }
            runCatching { db.seed.deleteSetting(shop, ConfigKey.DEFAULT_CURRENCY) }
            runBlocking {
                ShopConfigurationManager.refreshConfiguration()
                ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "12345"))
            }
        } finally {
            GlobalContext.getOrNull()?.let { GlobalContext.stopKoin() }
            db.close()
        }
    }

    /** A bill of [amount] on the day's session by the admin, paid and ended now. */
    fun bill(
        number: String,
        amount: String,
    ): Long {
        val now = currentTimeStamp()
        return db.fiscalRows.bill(
            employeeId = admin,
            tableSessionId = sessionId,
            billNumber = number,
            billAmount = BigDecimal(amount),
            paidAmount = BigDecimal(amount),
            tips = BigDecimal.ZERO,
            startTime = now,
            endTime = now,
        )
    }

    /** A COMPLETED EUR payment of [value] on [billId] with tender [typeId], paid now. */
    fun pay(
        billId: Long,
        typeId: Long,
        value: String,
        createsReceivable: Boolean? = null,
    ): Long =
        db.fiscalRows.payment(
            billId = billId,
            paymentTypeId = typeId,
            amount = BigDecimal(value),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = currentTimeStamp(),
            createsReceivable = createsReceivable,
        )

    val capturingSignProvider: TseSignProvider =
        object : TseSignProvider {
            private var txCounter = 0L

            override suspend fun quickSign(
                processType: String,
                processData: String,
                clientId: String,
            ): TseDto.SignResultDto {
                signed += Triple(processType, processData, clientId)
                txCounter += 1
                return TseDto.SignResultDto(
                    success = true,
                    processType = processType,
                    transactionNumber = txCounter,
                    signature = "SIG-$txCounter",
                    timestamp = 1_752_000_000L,
                    serialNumber = "AA".repeat(32),
                    signatureCounter = txCounter,
                    signatureAlgorithm = "ecdsa-plain-SHA384",
                    startTimestamp = 1_752_000_000L,
                )
            }

            override suspend fun startTransaction(
                processType: String,
                clientId: String,
            ) = throw NotImplementedError("the Z-Bon aggregate signs via quickSign only")

            override suspend fun updateTransaction(
                transactionNumber: Long,
                processData: String,
                clientId: String,
            ) = throw NotImplementedError("the Z-Bon aggregate signs via quickSign only")

            override suspend fun finishTransaction(
                transactionNumber: Long,
                processData: String,
                clientId: String,
                processType: String,
            ) = throw NotImplementedError("the Z-Bon aggregate signs via quickSign only")

            override suspend fun checkHealth(): TseDto.HealthCheckResultDto =
                TseDto.HealthCheckResultDto(
                    healthy = true,
                    initialized = true,
                    validTime = true,
                    passedSelfTest = true,
                    remainingSignatures = 1_000L,
                    availableCapacity = 1_000L,
                )

            override fun isConnected(): Boolean = true

            override fun getCachedMode(): String = "SIMULATION"

            override fun registerConnectionListener() = Unit

            override suspend fun restartConnection(): TseDto.HealthCheckResultDto? = null

            override fun close() = Unit
        }

    /**
     * The PDF service: the two halves the closing's in-closing Eigenbelege (payouts, count, top-up, Geldtransit) need are
     * answered — `renderEigenbelegPdf`, called before the closing's transaction (`PrerenderedClosing`), and
     * `recordGeneratedPdf`, which persists a document row inside it ([EngineEigenbelegPdf], asserting both on the
     * engine). Every other call throws an `Exception` that the closing's best-effort steps swallow.
     */
    private fun pdfStub(): PdfGenerationService =
        Proxy.newProxyInstance(
            PdfGenerationService::class.java.classLoader,
            arrayOf(PdfGenerationService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "renderEigenbelegPdf" -> return@newProxyInstance EngineEigenbelegPdf(db.engine).render("eigenbeleg-${++docCounter}.pdf")
                "recordGeneratedPdf" ->
                    return@newProxyInstance EngineEigenbelegPdf(db.engine).record(args[0] as GeneratedPdfFile, args[2] as UUID) { name ->
                        db.seed.documentRow(name, "/tmp/test/$name", "hash-$name", admin)
                    }
            }
            throw UnsupportedOperationException("Stub: PdfGenerationService.${method.name} is best-effort here")
        } as PdfGenerationService
}
