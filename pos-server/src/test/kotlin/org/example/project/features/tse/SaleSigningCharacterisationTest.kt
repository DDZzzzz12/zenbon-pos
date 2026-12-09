package org.example.project.features.tse

import io.ktor.http.HttpStatusCode
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.dto.tse.TseSigningQueueDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.infrastructure.di.httpClientModule
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.infrastructure.di.servicesModule
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.fiscal.fiscal
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins how the four sale-signing call sites — `createOrder`, `cancelOrderItems`, `createBill` and the
 * Storno Beleg of `deleteBill` — sign their Vorgang after the Phase-1 commit: which status the entity
 * gets, whether the TSE transaction is linked, the Nachsignierung queue row and its permanent cause,
 * what happens when queueing itself fails, the FAIL-mode rejection and the bill's late-signing note.
 *
 * The services come from the **production Koin modules**, resolved in an isolated application, so the
 * test does not depend on their constructors. Three bindings are replaced underneath them, never the
 * services themselves:
 * - the TSE device ([TseSignProvider]): it quick-signs, or is unreachable;
 * - [IShopConfigurationManager]: delegates to [ShopConfigurationManager] and records the TSE reads;
 * - [TseSigningQueueService]: the production implementation behind a recorder that can fail.
 *
 * The device always reports the SIMULATION path to the signer, so NORMAL mode signs through
 * quick-sign too; the status still follows the configured mode, which is what the services decide.
 *
 * On TestDb (step 5 S4d): the isolated application is built on the test database's engine (`reposModuleOn`), the
 * fixture rows (a terminal with a chosen client id, the two OPEN lines) come from the row builder, and every
 * observation is a plain SQL read of the columns the entity reads looked at.
 */
@Tag("testdb")
@DisplayName("Sale signing at the order, cancellation and bill call sites (characterisation)")
class SaleSigningCharacterisationTest {
    private lateinit var db: TestDbScope

    private enum class Site { CREATE_ORDER, CANCEL_ITEMS, CREATE_BILL, STORNO_BILL }

    /** One recorded `enqueue`, with the entity's signing status as the caller left it at that moment. */
    private data class EnqueueCall(
        val referenceId: String,
        val entityType: TseEntityType,
        val processType: String,
        val processData: String,
        val clientId: String,
        val reason: TseLateSigningReason,
        val reasonText: String,
        val statusAtCall: List<TseSigningStatus?>,
    )

    /** What the replaced bindings observe and how they behave. */
    private class Rig {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val enqueued: MutableList<EnqueueCall> = Collections.synchronizedList(mutableListOf())

        @Volatile var deviceUp = true

        @Volatile var enqueueFailure: Throwable? = null

        /** Thrown by the device's quick-sign: a signing error that is not a [PosException]. */
        @Volatile var signFailure: Throwable? = null

        /** The test database's reads, for the status the caller left at an enqueue. */
        lateinit var sql: TestSql
    }

    private class RecordingQueue(
        private val real: TseSigningQueueService,
        private val rig: Rig,
    ) : TseSigningQueueService by real {
        override suspend fun enqueue(
            referenceId: String,
            entityType: TseEntityType,
            processType: String,
            processData: String,
            clientId: String,
            reason: TseLateSigningReason,
            reasonText: String,
            openTseTransactionNumber: Long?,
        ): TseSigningQueueDto.QueueEntryResponseDto {
            rig.events += "queue.enqueue"
            rig.enqueued +=
                EnqueueCall(
                    referenceId,
                    entityType,
                    processType,
                    processData,
                    clientId,
                    reason,
                    reasonText,
                    statusesOf(rig.sql, entityType, referenceId),
                )
            rig.enqueueFailure?.let { throw it }
            return real.enqueue(referenceId, entityType, processType, processData, clientId, reason, reasonText, openTseTransactionNumber)
        }
    }

    /** The fixture one scenario runs against. */
    private class Fixture(
        val employeeId: String,
        val sessionId: Long,
        val tableId: Long,
        val productId: Long,
        val itemIds: List<Long>,
        val paymentTypeId: Long,
    ) {
        var originalBillId: Long? = null
    }

    /** What one call-site invocation produced. */
    private class Run(
        val fixture: Fixture,
        val error: Throwable?,
        val billReply: BillDto.BillResponseDto?,
        val koin: Koin,
    )

    @AfterEach
    fun reset() {
        BillNumberTracker.clearAll()
    }

    // ── NORMAL signed ────────────────────────────────────────────────────────────────────────────

    @Test fun `createOrder NORMAL signed`() = signedOnline(Site.CREATE_ORDER, TseMode.NORMAL, TseSigningStatus.SIGNED)

    @Test fun `cancelOrderItems NORMAL signed`() = signedOnline(Site.CANCEL_ITEMS, TseMode.NORMAL, TseSigningStatus.SIGNED)

    @Test fun `createBill NORMAL signed`() = signedOnline(Site.CREATE_BILL, TseMode.NORMAL, TseSigningStatus.SIGNED)

    @Test fun `storno bill NORMAL signed`() = signedOnline(Site.STORNO_BILL, TseMode.NORMAL, TseSigningStatus.SIGNED)

    // ── SIMULATION signed ────────────────────────────────────────────────────────────────────────

    @Test fun `createOrder SIMULATION signed`() = signedOnline(Site.CREATE_ORDER, TseMode.SIMULATION, TseSigningStatus.SIMULATION)

    @Test fun `cancelOrderItems SIMULATION signed`() = signedOnline(Site.CANCEL_ITEMS, TseMode.SIMULATION, TseSigningStatus.SIMULATION)

    @Test fun `createBill SIMULATION signed`() = signedOnline(Site.CREATE_BILL, TseMode.SIMULATION, TseSigningStatus.SIMULATION)

    @Test fun `storno bill SIMULATION signed`() = signedOnline(Site.STORNO_BILL, TseMode.SIMULATION, TseSigningStatus.SIMULATION)

    // ── no signature (DISABLED) ──────────────────────────────────────────────────────────────────

    @Test fun `createOrder no signature`() = noSignature(Site.CREATE_ORDER)

    @Test fun `cancelOrderItems no signature`() = noSignature(Site.CANCEL_ITEMS)

    @Test fun `createBill no signature`() = noSignature(Site.CREATE_BILL)

    @Test fun `storno bill no signature`() = noSignature(Site.STORNO_BILL)

    // ── failed + QUEUE ───────────────────────────────────────────────────────────────────────────

    @Test fun `createOrder failed and queued`() = failedAndQueued(Site.CREATE_ORDER)

    @Test fun `cancelOrderItems failed and queued`() = failedAndQueued(Site.CANCEL_ITEMS)

    @Test fun `createBill failed and queued`() = failedAndQueued(Site.CREATE_BILL)

    @Test fun `storno bill failed and queued`() = failedAndQueued(Site.STORNO_BILL)

    // ── failed + QUEUE, enqueue throws a PosException ────────────────────────────────────────────

    @Test fun `createOrder enqueue PosException leaves PENDING`() = enqueuePosExceptionLeavesPending(Site.CREATE_ORDER)

    @Test fun `cancelOrderItems enqueue PosException leaves PENDING`() = enqueuePosExceptionLeavesPending(Site.CANCEL_ITEMS)

    @Test fun `createBill enqueue PosException leaves PENDING`() = enqueuePosExceptionLeavesPending(Site.CREATE_BILL)

    @Test fun `storno bill enqueue PosException leaves PENDING`() = enqueuePosExceptionLeavesPending(Site.STORNO_BILL)

    // ── failed + QUEUE, enqueue throws something else: the order and cancel sites swallow it, the bill sites do not ──

    @Test fun `createOrder enqueue RuntimeException is swallowed and leaves PENDING`() = enqueueRuntimeExceptionSwallowed(Site.CREATE_ORDER)

    @Test fun `cancelOrderItems enqueue RuntimeException is swallowed and leaves PENDING`() = enqueueRuntimeExceptionSwallowed(Site.CANCEL_ITEMS)

    @Test fun `createBill enqueue RuntimeException propagates`() = enqueueRuntimeExceptionPropagates(Site.CREATE_BILL)

    @Test fun `storno bill enqueue RuntimeException propagates`() = enqueueRuntimeExceptionPropagates(Site.STORNO_BILL)

    // ── failed + FAIL ────────────────────────────────────────────────────────────────────────────

    @Test fun `createOrder failed in FAIL mode`() = failedInFailMode(Site.CREATE_ORDER)

    @Test fun `cancelOrderItems failed in FAIL mode`() = failedInFailMode(Site.CANCEL_ITEMS)

    @Test fun `createBill failed in FAIL mode`() = failedInFailMode(Site.CREATE_BILL)

    @Test fun `storno bill failed in FAIL mode`() = failedInFailMode(Site.STORNO_BILL)

    // ── signing throws something other than a PosException: only PosException is caught ──────────

    @Test fun `createOrder non-PosException from signing propagates`() = nonPosSigningErrorPropagates(Site.CREATE_ORDER)

    @Test fun `cancelOrderItems non-PosException from signing propagates`() = nonPosSigningErrorPropagates(Site.CANCEL_ITEMS)

    @Test fun `createBill non-PosException from signing propagates`() = nonPosSigningErrorPropagates(Site.CREATE_BILL)

    @Test fun `storno bill non-PosException from signing propagates`() = nonPosSigningErrorPropagates(Site.STORNO_BILL)

    // ── bill late-signing note ───────────────────────────────────────────────────────────────────

    @Test
    fun `createBill reply and detail carry the late-signing note`() =
        scenario(Site.CREATE_BILL, TseMode.NORMAL, deviceUp = false) { run ->
            assertNull(run.error)
            val reply = assertNotNull(run.billReply)
            val note = assertNotNull(reply.tseSigningNote, "a queued bill's reply must say why")
            assertTrue(note.pending)
            assertEquals("TSE_UNAVAILABLE", note.reasonCode)
            assertEquals(UNREACHABLE_TEXT, note.reasonText)
            assertNull(reply.tseTransactionId)
            val detail = run.koin.get<BillService>().getBillById(reply.billId.toString())
            assertEquals(note, detail.tseSigningNote)
        }

    @Test
    fun `storno bill detail carries the late-signing note`() =
        scenario(Site.STORNO_BILL, TseMode.NORMAL, deviceUp = false) { run ->
            assertNull(run.error)
            val reversalId = reversalOf(run.fixture).toString()
            val note =
                assertNotNull(
                    run.koin
                        .get<BillService>()
                        .getBillById(reversalId)
                        .tseSigningNote,
                )
            assertTrue(note.pending)
            assertEquals("TSE_UNAVAILABLE", note.reasonCode)
            assertEquals(UNREACHABLE_TEXT, note.reasonText)
            val original = run.koin.get<BillService>().getBillById(run.fixture.originalBillId.toString())
            assertNull(original.tseSigningNote, "the reversed bill itself was never queued")
        }

    @Test
    fun `createBill signed online carries no note and names its transaction`() =
        scenario(Site.CREATE_BILL, TseMode.NORMAL) { run ->
            val reply = assertNotNull(run.billReply)
            assertNull(reply.tseSigningNote)
            assertNotNull(reply.tseTransactionId)
            assertEquals(transactionIdOf(Site.CREATE_BILL, run.fixture), reply.tseTransactionId)
        }

    // ── order of the TSE reads ───────────────────────────────────────────────────────────────────

    @Test fun `createOrder reads mode then failure behaviour right before signing`() = readOrder(Site.CREATE_ORDER)

    @Test fun `cancelOrderItems reads mode then failure behaviour right before signing`() = readOrder(Site.CANCEL_ITEMS)

    @Test fun `createBill reads mode then failure behaviour right before signing`() = readOrder(Site.CREATE_BILL)

    @Test fun `storno bill reads mode then failure behaviour right before signing`() = readOrder(Site.STORNO_BILL)

    // ── case bodies ──────────────────────────────────────────────────────────────────────────────

    private fun signedOnline(
        site: Site,
        mode: TseMode,
        expected: TseSigningStatus,
    ) = scenario(site, mode) { run ->
        assertNull(run.error, "an online-signed Vorgang must not fail: ${run.error}")
        assertStatuses(expected, site, run.fixture)
        assertTrue(linkedOf(site, run.fixture).all { it }, "the TSE transaction must be linked")
        assertNoQueueWork(run)
    }

    private fun noSignature(site: Site) =
        scenario(site, TseMode.DISABLED) { run ->
            assertNull(run.error)
            assertStatuses(TseSigningStatus.DISABLED, site, run.fixture)
            assertTrue(linkedOf(site, run.fixture).none { it }, "no TSE transaction exists to link")
            assertNoQueueWork(run)
        }

    private fun failedAndQueued(site: Site) =
        scenario(site, TseMode.NORMAL, deviceUp = false) { run ->
            assertNull(run.error, "QUEUE mode must accept the Vorgang: ${run.error}")
            val call = run.enqueuedOnce()
            assertEquals(queueReferenceOf(site, run.fixture), call.referenceId)
            assertEquals(entityTypeOf(site), call.entityType)
            assertEquals(processTypeOf(site), call.processType)
            assertEquals(CLIENT_ID, call.clientId)
            assertTrue(call.processData.isNotBlank())
            assertEquals(TseLateSigningReason.TSE_UNAVAILABLE, call.reason)
            assertEquals(UNREACHABLE_TEXT, call.reasonText)
            assertTrue(
                call.statusAtCall.isNotEmpty() &&
                    call.statusAtCall.all {
                        it == TseSigningStatus.QUEUED
                    },
                "the caller writes QUEUED before queueing: ${call.statusAtCall}",
            )
            assertTrue(linkedOf(site, run.fixture).none { it })

            val rows = queueRows()
            assertEquals(1, rows.size, "exactly one queue row: $rows")
            val row = rows.single()
            assertEquals(call.referenceId, row.referenceId)
            assertEquals(call.entityType, row.entityType)
            assertEquals(call.processType, row.processType)
            assertEquals(call.processData, row.processData)
            assertEquals(CLIENT_ID, row.clientId)

            val late = lateRows().single()
            assertEquals(call.referenceId, late.referenceId)
            assertEquals(call.entityType, late.entityType)
            assertEquals("TSE_UNAVAILABLE", late.reasonCode)
            assertEquals(UNREACHABLE_TEXT, late.reasonText)

            // The queue marks the queued entity PENDING itself.
            assertStatuses(TseSigningStatus.PENDING, site, run.fixture)
        }

    private fun enqueuePosExceptionLeavesPending(site: Site) =
        scenario(
            site,
            TseMode.NORMAL,
            deviceUp = false,
            enqueueFailure = PosException(PosErrorCode.INTERNAL_ERROR, HttpStatusCode.InternalServerError, "queue down (test)"),
        ) { run ->
            assertNull(run.error, "a failed enqueue must not fail the Vorgang: ${run.error}")
            val call = run.enqueuedOnce()
            assertTrue(call.statusAtCall.all { it == TseSigningStatus.QUEUED })
            assertStatuses(TseSigningStatus.PENDING, site, run.fixture)
            assertTrue(queueRows().isEmpty())
            assertTrue(lateRows().isEmpty())
        }

    private fun enqueueRuntimeExceptionPropagates(site: Site) =
        scenario(site, TseMode.NORMAL, deviceUp = false, enqueueFailure = IllegalStateException("queue down (test)")) { run ->
            val error = assertIs<IllegalStateException>(run.error, "only a PosException from enqueue is caught here")
            assertEquals("queue down (test)", error.message)
            run.enqueuedOnce()
            assertStatuses(TseSigningStatus.QUEUED, site, run.fixture)
            assertTrue(queueRows().isEmpty())
        }

    private fun enqueueRuntimeExceptionSwallowed(site: Site) =
        scenario(site, TseMode.NORMAL, deviceUp = false, enqueueFailure = IllegalStateException("queue down (test)")) { run ->
            assertNull(run.error, "the order and the cancellation catch every exception from enqueue: ${run.error}")
            run.enqueuedOnce()
            assertStatuses(TseSigningStatus.PENDING, site, run.fixture)
            assertTrue(queueRows().isEmpty())
        }

    private fun failedInFailMode(site: Site) =
        scenario(site, TseMode.NORMAL, failure = TseFailureBehavior.FAIL, deviceUp = false) { run ->
            val error = assertIs<PosException>(run.error, "FAIL mode must reject the Vorgang")
            assertEquals(PosErrorCode.TSE_SIGNING_FAILED, error.code)
            assertEquals(HttpStatusCode.ServiceUnavailable, error.httpStatus)
            assertEquals(failMessageOf(site, run.fixture), error.message)
            assertTrue(run.enqueuedCalls().isEmpty())
            assertTrue(queueRows().isEmpty())
            assertTrue(lateRows().isEmpty())
            when (site) {
                Site.CREATE_ORDER -> {
                    assertStatuses(TseSigningStatus.FAILED, site, run.fixture)
                    assertEquals(OrderStatus.CANCELLED.name, orderOf(run.fixture)["order_status"])
                }
                Site.CANCEL_ITEMS -> {
                    val statuses = run.fixture.itemIds.map { db.sql.string("SELECT item_status FROM t_order_item WHERE id = ?", it) }
                    assertTrue(statuses.all { it == ItemStatus.OPEN.name }, "items reverted to OPEN")
                    assertTrue(db.sql.long("SELECT count(*) FROM cancellation") == 0L, "cancellation rows deleted")
                }
                Site.CREATE_BILL, Site.STORNO_BILL -> assertStatuses(TseSigningStatus.FAILED, site, run.fixture)
            }
        }

    /**
     * A non-[PosException] from the signer is not a TSE failure outcome: it escapes the service call
     * unchanged, before any status is written, so nothing is queued and the Vorgang is neither marked
     * signed nor queued (it keeps the status Phase 1 committed, for the pending sweeper).
     */
    private fun nonPosSigningErrorPropagates(site: Site) =
        scenario(site, TseMode.NORMAL, signFailure = IllegalStateException("device exploded (test)")) { run ->
            val error = assertIs<IllegalStateException>(run.error, "only a PosException from signing is caught")
            assertEquals("device exploded (test)", error.message)
            assertTrue("device.quickSign" in run.events, "the device must have been asked to sign: ${run.events}")
            assertNoQueueWork(run)
            assertTrue(linkedOf(site, run.fixture).none { it }, "no TSE transaction may be linked")
            val statuses = statusesOf(site, run.fixture)
            val settled =
                setOf(TseSigningStatus.SIGNED, TseSigningStatus.SIMULATION, TseSigningStatus.QUEUED, TseSigningStatus.DISABLED, TseSigningStatus.FAILED)
            assertTrue(statuses.isNotEmpty() && statuses.none { it in settled }, "Phase 2 must not have written a status: $statuses")
        }

    private fun readOrder(site: Site) =
        scenario(site, TseMode.SIMULATION) { run ->
            assertNull(run.error)
            val events = run.events
            val firstDevice = events.indexOfFirst { it.startsWith("device.") }
            assertTrue(firstDevice >= 2, "events: $events")
            assertEquals(
                listOf("config.getTseMode", "config.getTseConfig"),
                events.subList(firstDevice - 2, firstDevice),
                "Phase 2 reads the mode, then the failure behaviour, then signs: $events",
            )
            assertEquals(
                listOf(
                    "device.checkHealth",
                    "device.isConnected",
                    "device.getCachedMode",
                    "device.isConnected",
                    "device.getCachedMode",
                    "device.quickSign",
                ),
                events.drop(firstDevice),
                "nothing reads the TSE config after signing, and nothing is queued: $events",
            )
        }

    // ── scenario driver ──────────────────────────────────────────────────────────────────────────

    private fun scenario(
        site: Site,
        mode: TseMode,
        failure: TseFailureBehavior = TseFailureBehavior.QUEUE,
        deviceUp: Boolean = true,
        enqueueFailure: Throwable? = null,
        signFailure: Throwable? = null,
        check: suspend (RunWithRig) -> Unit,
    ) = testDbApp(setupData = { it.seed.shop() }) { _, scope ->
        db = scope
        val rig = Rig()
        rig.sql = scope.sql
        val koin = isolatedKoin(rig)
        try {
            val fixture = seed(site)
            if (site == Site.STORNO_BILL) {
                setConfig(TseMode.DISABLED, TseFailureBehavior.QUEUE)
                fixture.originalBillId = createBill(koin, fixture).billId
            }
            setConfig(mode, failure)
            rig.deviceUp = deviceUp
            rig.enqueueFailure = enqueueFailure
            rig.signFailure = signFailure
            rig.events.clear()
            rig.enqueued.clear()
            var reply: BillDto.BillResponseDto? = null
            val error =
                try {
                    reply = invoke(site, koin, fixture)
                    null
                } catch (e: Throwable) {
                    e
                }
            // Proves the service under test was built in this application, with the recording
            // bindings, and not shared from the global one.
            assertTrue("config.getTseConfig" in synchronized(rig.events) { rig.events.toList() }, "the service did not read the recording config")
            check(RunWithRig(Run(fixture, error, reply, koin), rig))
        } finally {
            setConfig(TseMode.DISABLED, TseFailureBehavior.QUEUE)
            koin.close()
        }
    }

    /** A [Run] plus the rig's recordings, frozen at the end of the call. */
    private class RunWithRig(
        run: Run,
        private val rig: Rig,
    ) {
        val fixture = run.fixture
        val error = run.error
        val billReply = run.billReply
        val koin = run.koin
        val events: List<String> = synchronized(rig.events) { rig.events.toList() }

        fun enqueuedCalls(): List<EnqueueCall> = synchronized(rig.enqueued) { rig.enqueued.toList() }

        fun enqueuedOnce(): EnqueueCall {
            val calls = enqueuedCalls()
            assertEquals(1, calls.size, "exactly one enqueue: $calls")
            return calls.single()
        }
    }

    private suspend fun invoke(
        site: Site,
        koin: Koin,
        fixture: Fixture,
    ): BillDto.BillResponseDto? =
        when (site) {
            Site.CREATE_ORDER -> {
                koin.get<OrderService>().createOrder(
                    request =
                        OrderDto.CreateOrderRequestDto(
                            tableInfoId = fixture.sessionId,
                            tableId = fixture.tableId,
                            orderItems =
                                listOf(
                                    OrderItemDto.CreateOrderItemRequestDto(
                                        productId = fixture.productId,
                                        unitPrice = "6.0",
                                        quantity = 1,
                                        discount = 1.0,
                                    ),
                                ),
                        ),
                    employeeId = fixture.employeeId,
                    deviceId = DEVICE_ID,
                    actorCapabilities = emptySet(),
                )
                null
            }
            Site.CANCEL_ITEMS -> {
                koin.get<OrderItemService>().cancelOrderItems(
                    item = fixture.itemIds,
                    employeeId = fixture.employeeId,
                    deviceId = DEVICE_ID,
                    reason = "characterisation",
                    sourceTableId = fixture.tableId,
                )
                null
            }
            Site.CREATE_BILL -> createBill(koin, fixture)
            Site.STORNO_BILL -> {
                koin.get<BillService>().deleteBill(
                    employeeId = fixture.employeeId,
                    deviceId = DEVICE_ID,
                    billId = fixture.originalBillId.toString(),
                    deletingReason = "characterisation",
                )
                null
            }
        }

    private suspend fun createBill(
        koin: Koin,
        fixture: Fixture,
    ): BillDto.BillResponseDto =
        koin.get<BillService>().createBill(
            employeeId = fixture.employeeId,
            deviceId = DEVICE_ID,
            request =
                BillDto.CreateBillRequestDto(
                    tableSessionId = fixture.sessionId,
                    orderItems = fixture.itemIds,
                    billAmount = "12.00",
                    tips = "0.00",
                    payments = listOf(PaymentDto.PaymentRequest("12.00", fixture.paymentTypeId)),
                ),
        )

    private suspend fun setConfig(
        mode: TseMode,
        failure: TseFailureBehavior,
    ) {
        ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = mode, timeAdminPin = "86420", failureBehavior = failure))
    }

    private fun seed(site: Site): Fixture {
        val admin = db.seed.admin(employeeNumber = "SSC_A", username = "ssc_a")
        val cash = db.seed.paymentType("Bar_SSC", isCash = true)
        val vat19 = db.seed.defaultVatRates().first()
        val tws = db.seed.tableWithSession("SSC_1")
        val category = db.seed.category("SSC Cat")
        val product = db.seed.product(category.id, name = "SSC Product", productNumber = "SSC_1", price = "6.0000")
        val now = currentTimeStamp()
        db.seed.rows.insert(
            "terminals",
            "device_id" to DEVICE_ID,
            "terminal_id" to CLIENT_ID,
            "registered_at" to now,
            "last_seen_at" to now,
            "fiscal" to true,
            "tse_client_registered" to true,
            "is_active" to true,
        )
        // The session is the admin's (the H2 fixture re-owned the cashier's session).
        db.seed.rows.update("table_session", set = mapOf("employee_id" to admin.id), where = mapOf("table_session_id" to tws.sessionId))
        val itemIds =
            if (site == Site.CREATE_ORDER) {
                emptyList()
            } else {
                (1..2).map { n ->
                    db.seed.rows.insert(
                        "t_order_item",
                        "table_session_id" to tws.sessionId,
                        "product_id" to product.id,
                        "unit_price" to "6.00",
                        "final_price" to "6.00",
                        "item_status" to ItemStatus.OPEN,
                        "vat_id" to vat19,
                        "discount" to "1",
                        "custom_price" to false,
                        "take_away" to false,
                        "transferred" to false,
                        "side_notes" to "line $n",
                    )
                }
            }
        return Fixture(
            employeeId = admin.id.toString(),
            sessionId = tws.sessionId,
            tableId = tws.tableId,
            productId = product.id,
            itemIds = itemIds,
            paymentTypeId = cash.id,
        )
    }

    // ── observations ─────────────────────────────────────────────────────────────────────────────

    private fun orderOf(fixture: Fixture): Map<String, Any?> =
        db.sql
            .rows(
                "SELECT id, order_number, order_status, tse_signing_status, tse_transaction_id FROM t_order WHERE table_session_id = ?",
                fixture.sessionId,
            ).single()

    private fun cancellationsOf(fixture: Fixture): List<Map<String, Any?>> =
        fixture.itemIds.map { id ->
            db.sql.rows("SELECT id, batch_id, tse_signing_status, tse_transaction_id FROM cancellation WHERE order_item_id = ?", id).single()
        }

    private fun billRow(id: Long): Map<String, Any?> =
        db.sql.rows("SELECT id, bill_number, tse_signing_status, tse_transaction_id FROM bill WHERE id = ?", id).single()

    private fun billOf(fixture: Fixture): Map<String, Any?> =
        db.sql
            .rows(
                "SELECT id, bill_number, tse_signing_status, tse_transaction_id FROM bill WHERE table_session = ? AND deleted_bill_id IS NULL",
                fixture.sessionId,
            ).single()

    private fun reversalOf(fixture: Fixture): Long = db.sql.long("SELECT id FROM bill WHERE deleted_bill_id = ?", fixture.originalBillId!!)

    private fun Map<String, Any?>.status(): TseSigningStatus? = (this["tse_signing_status"] as String?)?.let(TseSigningStatus::valueOf)

    private fun Map<String, Any?>.linked(): Boolean = this["tse_transaction_id"] != null

    private fun statusesOf(
        site: Site,
        fixture: Fixture,
    ): List<TseSigningStatus?> =
        when (site) {
            Site.CREATE_ORDER -> listOf(orderOf(fixture).status())
            Site.CANCEL_ITEMS -> cancellationsOf(fixture).map { it.status() }
            Site.CREATE_BILL -> listOf(billOf(fixture).status())
            Site.STORNO_BILL -> listOf(billRow(reversalOf(fixture)).status())
        }

    private fun linkedOf(
        site: Site,
        fixture: Fixture,
    ): List<Boolean> =
        when (site) {
            Site.CREATE_ORDER -> listOf(orderOf(fixture).linked())
            Site.CANCEL_ITEMS -> cancellationsOf(fixture).map { it.linked() }
            Site.CREATE_BILL -> listOf(billOf(fixture).linked())
            Site.STORNO_BILL -> listOf(billRow(reversalOf(fixture)).linked())
        }

    private fun transactionIdOf(
        site: Site,
        fixture: Fixture,
    ): Long? =
        when (site) {
            Site.CREATE_BILL -> billOf(fixture)["tse_transaction_id"] as Long?
            else -> error("only bills are asked")
        }

    private fun queueReferenceOf(
        site: Site,
        fixture: Fixture,
    ): String =
        when (site) {
            Site.CREATE_ORDER -> orderOf(fixture)["id"].toString()
            Site.CANCEL_ITEMS -> cancellationsOf(fixture).map { it["batch_id"] as String? }.toSet().single()!!
            Site.CREATE_BILL -> billOf(fixture)["id"].toString()
            Site.STORNO_BILL -> reversalOf(fixture).toString()
        }

    private fun entityTypeOf(site: Site): TseEntityType =
        when (site) {
            Site.CREATE_ORDER -> TseEntityType.ORDER
            Site.CANCEL_ITEMS -> TseEntityType.CANCELLATION
            Site.CREATE_BILL, Site.STORNO_BILL -> TseEntityType.BILL
        }

    private fun processTypeOf(site: Site): String =
        when (site) {
            Site.CREATE_ORDER, Site.CANCEL_ITEMS -> "Bestellung-V1"
            Site.CREATE_BILL, Site.STORNO_BILL -> "Kassenbeleg-V1"
        }

    private fun failMessageOf(
        site: Site,
        fixture: Fixture,
    ): String =
        when (site) {
            Site.CREATE_ORDER -> "TSE signing failed for order ${orderOf(fixture)["order_number"]}"
            Site.CANCEL_ITEMS -> "TSE signing failed for cancellation of items ${fixture.itemIds}"
            Site.CREATE_BILL -> "TSE signing failed for bill ${billOf(fixture)["bill_number"]}"
            Site.STORNO_BILL -> "TSE signing failed for reversal bill ${billRow(reversalOf(fixture))["bill_number"]}"
        }

    private fun assertStatuses(
        expected: TseSigningStatus,
        site: Site,
        fixture: Fixture,
    ) {
        val actual = statusesOf(site, fixture)
        assertTrue(actual.isNotEmpty() && actual.all { it == expected }, "expected all $expected, got $actual")
    }

    private fun assertNoQueueWork(run: RunWithRig) {
        assertTrue(run.enqueuedCalls().isEmpty(), "nothing may be queued: ${run.enqueuedCalls()}")
        assertTrue(queueRows().isEmpty())
        assertTrue(lateRows().isEmpty())
    }

    private data class QueueRow(
        val referenceId: String,
        val entityType: TseEntityType,
        val processType: String,
        val processData: String,
        val clientId: String,
    )

    private data class LateRow(
        val referenceId: String,
        val entityType: TseEntityType,
        val reasonCode: String,
        val reasonText: String,
    )

    private fun queueRows(): List<QueueRow> =
        db.sql.rows("SELECT reference_id, entity_type, process_type, process_data, client_id FROM tse_signing_queue ORDER BY id").map {
            QueueRow(
                it["reference_id"] as String,
                TseEntityType.valueOf(it["entity_type"] as String),
                it["process_type"] as String,
                it["process_data"] as String,
                it["client_id"] as String,
            )
        }

    private fun lateRows(): List<LateRow> =
        db.sql.rows("SELECT reference_id, entity_type, reason_code, reason_text FROM tse_late_signing ORDER BY id").map {
            LateRow(
                it["reference_id"] as String,
                TseEntityType.valueOf(it["entity_type"] as String),
                it["reason_code"] as String,
                it["reason_text"] as String,
            )
        }

    // ── replaced bindings ────────────────────────────────────────────────────────────────────────

    private fun isolatedKoin(rig: Rig): Koin =
        koinApplication(createEagerInstances = false) {
            allowOverride(true)
            modules(
                serializationModule,
                httpClientModule,
                reposModuleOn { db.engine },
                servicesModule,
                module {
                    // A Koin module holds its singletons in the module object, so this application
                    // shares every instance the global test application already built (the eager TSE
                    // workers build the signer and the factory). Redeclaring them gives fresh ones.
                    single<TseSignProvider> { device(rig) }
                    single { TseVorgangSigner(get(), get(), get(), get(), get()) }
                    single<TseServiceFactory> { TseServiceFactory(get(), get()) }
                    single<IShopConfigurationManager> { recordingConfig(rig) }
                    single<TseSigningQueueService> {
                        RecordingQueue(
                            db.fiscal.queueService(
                                provider = get(),
                                audit = get(),
                                signer = get(),
                                statusWriter = get(),
                                transactions = get(),
                                queueRepository = get(),
                            ),
                            rig,
                        )
                    }
                },
            )
        }.koin

    private fun recordingConfig(rig: Rig): IShopConfigurationManager =
        Proxy.newProxyInstance(
            IShopConfigurationManager::class.java.classLoader,
            arrayOf(IShopConfigurationManager::class.java),
        ) { _, method, args ->
            if (method.name == "getTseMode" || method.name == "getTseConfig") rig.events += "config.${method.name}"
            try {
                method.invoke(ShopConfigurationManager, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as IShopConfigurationManager

    private fun device(rig: Rig): TseSignProvider =
        Proxy.newProxyInstance(
            TseSignProvider::class.java.classLoader,
            arrayOf(TseSignProvider::class.java),
        ) { _, method, args ->
            when (method.name) {
                "toString" -> return@newProxyInstance "CharacterisationDevice"
                "hashCode" -> return@newProxyInstance 0
                "equals" -> return@newProxyInstance false
            }
            rig.events += "device.${method.name}"
            when (method.name) {
                "quickSign" ->
                    rig.signFailure?.let { throw it } ?: TseDto.SignResultDto(
                        success = true,
                        processType = args!![0] as String,
                        transactionNumber = 41L,
                        signature = "U0lH",
                        timestamp = 1_790_000_000L,
                        serialNumber = "AA".repeat(32),
                        signatureCounter = 82L,
                        signatureAlgorithm = "ecdsa-plain-SHA384",
                        startTimestamp = 1_790_000_000L,
                    )
                "checkHealth" ->
                    TseDto.HealthCheckResultDto(
                        healthy = rig.deviceUp,
                        initialized = rig.deviceUp,
                        validTime = rig.deviceUp,
                        passedSelfTest = rig.deviceUp,
                        remainingSignatures = 1_000L,
                        availableCapacity = 1_000L,
                    )
                "isConnected" -> rig.deviceUp
                "getCachedMode" -> "SIMULATION"
                else -> throw UnsupportedOperationException("TseSignProvider.${method.name} is not used here")
            }
        } as TseSignProvider

    private companion object {
        const val DEVICE_ID = "ssc-device"
        const val CLIENT_ID = "SSC-CLIENT"
        const val UNREACHABLE_TEXT = "TSE_UNREACHABLE: TSE Server is unavailable"

        /** The entity's signing status as stored right now, read on its own connection. */
        fun statusesOf(
            sql: TestSql,
            type: TseEntityType,
            referenceId: String,
        ): List<TseSigningStatus?> {
            val query =
                when (type) {
                    TseEntityType.ORDER -> "SELECT tse_signing_status FROM t_order WHERE id = ?"
                    TseEntityType.BILL -> "SELECT tse_signing_status FROM bill WHERE id = ?"
                    TseEntityType.CANCELLATION -> "SELECT tse_signing_status FROM cancellation WHERE batch_id = ? ORDER BY id"
                    else -> return emptyList()
                }
            val key: Any = if (type == TseEntityType.CANCELLATION) referenceId else referenceId.toLong()
            val found = sql.strings(query, key).map { it?.let(TseSigningStatus::valueOf) }
            // An entity read by id answers null when the row is gone, as `findById` did.
            return if (type != TseEntityType.CANCELLATION && found.isEmpty()) listOf(null) else found
        }
    }
}
