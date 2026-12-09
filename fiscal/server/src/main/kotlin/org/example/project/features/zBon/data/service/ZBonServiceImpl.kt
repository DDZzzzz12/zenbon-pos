/**
 * Implementation of [ZBonService].
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from `Result<T, Error>` in Stage B Batch 3.
 *
 * Integrates with TSE for signing Kassenbuch entries created during Z-Bon report
 * generation for German KassenSichV compliance. The TSE module remains
 * Result-based; FAIL-mode branches throw [PosException], QUEUE-mode falls through.
 */
package org.example.project.features.zBon.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.db.DatabaseEngine
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.cardTerminal.domain.service.CardSettlementService
import org.example.project.features.cardTerminal.domain.service.CardTerminalService
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.CashBookTransferServiceImpl
import org.example.project.features.kassenbuch.data.service.CashCountDifference
import org.example.project.features.kassenbuch.data.service.ClosingCashCountBooker
import org.example.project.features.kassenbuch.data.service.ClosingTipPayoutBooker
import org.example.project.features.kassenbuch.data.service.ClosingTipPayoutPlan
import org.example.project.features.kassenbuch.data.service.ClosingTopUp
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.features.kassenbuch.data.service.KassenbuchTseSigner
import org.example.project.features.kassenbuch.data.service.KassenminusGuard
import org.example.project.features.kassenbuch.domain.KassenbuchEntryDrafts
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.product.domain.service.FavouriteProductService
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.features.zBon.domain.CashScope
import org.example.project.features.zBon.domain.ClosingAggregateLines
import org.example.project.features.zBon.domain.ClosingCashTransfer
import org.example.project.features.zBon.domain.ClosingKassenbuchBuckets
import org.example.project.features.zBon.domain.ClosingLedgerSimulation
import org.example.project.features.zBon.domain.ClosingSigner
import org.example.project.features.zBon.domain.ClosingTaxGroups
import org.example.project.features.zBon.domain.DrawerCashDerivation
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.OpenBusinessCheck
import org.example.project.features.zBon.domain.OpenPeriodTips
import org.example.project.features.zBon.domain.ZBonOwnerTipRule
import org.example.project.features.zBon.domain.ZBonPeriodOverlapException
import org.example.project.features.zBon.domain.ZBonPromotionTotals
import org.example.project.features.zBon.domain.ZBonRevenueRule
import org.example.project.features.zBon.domain.models.NewEmployeeZBonPaymentBreakdown
import org.example.project.features.zBon.domain.models.NewEmployeeZBonSummary
import org.example.project.features.zBon.domain.models.NewTaxGroup
import org.example.project.features.zBon.domain.models.NewZBonPaymentSummary
import org.example.project.features.zBon.domain.models.NewZBonPromotionSummary
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.models.ZBonTotals
import org.example.project.features.zBon.domain.repository.EmployeeTipPayoutRepository
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.features.zBon.mapper.toResponseDto
import org.example.project.features.zBon.mapper.toStatusDto
import org.example.project.features.zBon.mapper.zBonDisplayName
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.toBigDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.util.UUID
import kotlin.time.ExperimentalTime

class ZBonServiceImpl(
    private val cashBookTransferService: CashBookTransferServiceImpl,
    private val tseServiceFactory: TseServiceFactory,
    private val tseSigningQueueService: TseSigningQueueService,
    private val terminalRepository: TerminalRepository,
    private val documents: KassenbuchDocuments,
    private val favouriteProductService: FavouriteProductService,
    private val configManager: IShopConfigurationManager,
    private val cardTerminalService: CardTerminalService,
    private val cardSettlementService: CardSettlementService,
    /** The open tables' refusal and release, with the cards of the sessions it ends. */
    private val tableRelease: ClosingTableRelease,
    /** Names the original bill behind a clearing bill's invoice for the drawer derivation (accounting port). */
    private val invoices: BillInvoiceLink,
    /** The in-closing writers' row writer and Beleg-Nr source. */
    private val kassenbuchWriter: KassenbuchEntryWriter,
    /** The open period's bills as records: the closing's bills and takings, the open-period tips and the Kassenminus guard. */
    private val drawer: DrawerCashDerivation,
    /** The closings as records: the balance gate's previous closing, the closing's figures and its tip-payout positions. */
    private val zBonRecords: ZBonRecordRepository,
    /** What each employee may still be paid out of a closing's tips. */
    private val tipLedger: EmployeeTipPayoutLedger,
    /** "Is there business to close?": the closing's nothing-to-close refusal. */
    private val openBusiness: OpenBusinessCheck,
    /** The stored closings' reports as records: every Z-Bon read. */
    private val views: ZBonViews,
    /** The shop the closing-readiness check resolves the fiscal book of, and the shop a closing is taken for. */
    private val shops: ShopInfoRepository,
    /** The closing's `zbon` row, its summary tables and the ecr rows it reads and stamps, as records. */
    private val closingRows: ZBonClosingRows,
    /**
     * The closing's audit rows (`CREATE_REPORT`, and the in-closing payouts' and settlements'). Every call wraps the
     * session-locked block or follows it, never runs inside it or between its transactions: under the session lock the
     * closing holds the one pinned connection, and an independent audit transaction opened between two of its
     * transactions would silently run on that connection.
     */
    private val auditor: OperationAuditor,
    private val engine: DatabaseEngine,
    /** The Kassenminus guard's and the in-closing count's balance reads. */
    private val kassenbuchRecords: KassenbuchRecordRepository,
    /** The in-closing entries' document links. */
    private val kassenbuchLinks: KassenbuchDocumentLinks = KassenbuchDocumentLinks(kassenbuchRecords, documents),
    /** The in-closing tip payouts' recipients. */
    private val employees: EmployeeRepository,
    /** The in-closing tip payout and settlement rows. */
    private val tipPayouts: EmployeeTipPayoutRepository,
    /** The audit trail of the closing's signings: a lost TSE answer's `TSE_POSSIBLE_DOUBLE_SIGN` row (follow-up 6(c)). */
    transactionAudit: TransactionAuditService,
    /**
     * The forecast of the Eigenbelege the closing books inside itself, from reads (lead ruling 6, (A″)), and the
     * balance gate it shares with the closing.
     */
    private val forecaster: ClosingEigenbelegForecaster =
        ClosingEigenbelegForecaster(
            employees = employees,
            shops = shops,
            cashBooks = CashBookRecordRepositoryImpl(engine, ::currentTimeStamp),
            zBonRecords = zBonRecords,
            closingRows = closingRows,
            drawer = drawer,
            openBusiness = openBusiness,
            kassenbuch = kassenbuchRecords,
            invoices = invoices,
        ),
) : ZBonService {
    private val logger = LoggerFactory.getLogger(ZBonServiceImpl::class.java)

    /** The open period's employee tips: the closing dialog's preview and the closing's payout checks. */
    private val openPeriodTips = OpenPeriodTips(drawer, employees)

    /** The read endpoints' and the in-closing audit reads' transactions. */
    private val tx = engine.transactor

    /** Cash books as records: the source book of the closing's top-up (`ClosingTopUp`) and the in-closing writers. */
    private val cashBookRecords: CashBookRecordRepository = CashBookRecordRepositoryImpl(engine, ::currentTimeStamp)

    /**
     * The one Kassenbuch signing path (FAIL/QUEUE/PENDING decision, status write, Nachsignieren
     * enqueue), shared with KassenbuchServiceImpl and CashBookTransferServiceImpl. The closing
     * used to hand-roll phase 2 for its aggregate and never wrote the header's status — the row
     * sat at PENDING while carrying a signature — and never signed its Geldtransit leg at all.
     */
    private val tseSigner = KassenbuchTseSigner(configManager, tseServiceFactory, tseSigningQueueService, kassenbuchRecords, tx, transactionAudit)

    /**
     * Books the employee-tip payouts a closing carries (F58) inside the closing's own transaction.
     */
    private val closingTipPayoutBooker =
        ClosingTipPayoutBooker(kassenbuchWriter, kassenbuchLinks, cashBookRecords, tipPayouts, employees)

    /** Books the dialog's drawer count inside the closing's own transaction (F58), after the payouts. */
    private val closingCashCountBooker =
        ClosingCashCountBooker(kassenbuchWriter, kassenbuchLinks, cashBookRecords, kassenbuchRecords)

    /** Phase 1's locked transaction, with the in-closing Eigenbelege forecast, rendered before it and bound in it. */
    private val prerenderedClosing = PrerenderedClosing(forecaster, documents, engine, shops, cashBookRecords)

    override suspend fun getAllReports(): List<ZBonDto.ZBonResponseDto> {
        val currency = configManager.getDefaultCurrency()
        return tx.run { views.loadList(zBonRecords.all()) }.map { it.toResponseDto(currency) }
    }

    override suspend fun getReportById(
        id: Long,
        withKassenbuchData: Boolean,
    ): ZBonDto.ZBonResponseDto {
        val currency = configManager.getDefaultCurrency()
        val view = tx.run { views.load(id, withKassenbuch = withKassenbuchData, withTipPayouts = true) } ?: throw zBonNotFound(id)
        return view.toResponseDto(currency)
    }

    override suspend fun getReportsByDateRange(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
    ): List<ZBonDto.ZBonResponseDto> {
        if (startDate >= endDate) {
            throw validationFailed("Start date must be before end date")
        }
        val currency = configManager.getDefaultCurrency()
        return tx.run { views.loadList(zBonRecords.endedBetween(startDate, endDate)) }.map { it.toResponseDto(currency) }
    }

    override suspend fun getLatestReportByShop(): ZBonDto.ZBonResponseDto? {
        val currency = configManager.getDefaultCurrency()
        return tx.run { zBonRecords.latestByCreatedAt()?.let { views.loadList(listOf(it)).single() } }?.toResponseDto(currency)
    }

    override suspend fun getOpenPeriodTips(): List<ZBonDto.OpenPeriodTipDto> =
        tx.run {
            openPeriodTips.current().map { position ->
                ZBonDto.OpenPeriodTipDto(
                    employeeId = position.employee.id.toString(),
                    employeeNumber = position.employee.employeeNumber,
                    employeeName = position.employee.zBonDisplayName(),
                    tipTotal = position.total.toDecimalString(),
                    cashTip = position.cash.toDecimalString(),
                    cardTip = position.card.toDecimalString(),
                )
            }
        }

    override suspend fun getClosingReadiness(deviceId: String): ZBonDto.ClosingReadinessDto {
        val mode = configManager.getTseMode()
        val transfer = dailyTransferConfigured(configManager.getCashBookTransferTargetId())
        val currency = configManager.getDefaultCurrency()
        // A write transaction: `fiscalBookFor` creates the shop's Ladenkasse when it has none yet.
        return tx.run(write = true) {
            val shop =
                shops.first()
                    ?: throw PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, "Shop info not found")
            when (val r = ClosingSigner.resolve(terminalRepository, deviceId, mode, cashBookRecords.fiscalBookFor(shop.shopId))) {
                is ClosingSigner.Resolution.Resolved ->
                    ZBonDto.ClosingReadinessDto(
                        signerName = r.signerName,
                        dailyTransferConfigured = transfer,
                        currency = currency,
                        tseDisabled = mode == TseMode.DISABLED,
                    )
                is ClosingSigner.Resolution.Unavailable ->
                    ZBonDto.ClosingReadinessDto(
                        signerName = r.signerName,
                        signerProblem = r.problem,
                        dailyTransferConfigured = transfer,
                        currency = currency,
                        tseDisabled = mode == TseMode.DISABLED,
                    )
            }
        }
    }

    /** A daily Geldtransit target is configured and usable — the same test the closing applies before booking one. */
    private suspend fun dailyTransferConfigured(targetId: Long?): Boolean {
        if (targetId == null) return false
        return tx.run { cashBookRecords.findById(targetId)?.let { it.isActive && !it.isFiscal } ?: false }
    }

    @OptIn(ExperimentalTime::class)
    @Suppress("DefaultLocale")
    override suspend fun createReport(
        employeeId: String,
        deviceId: String,
        countedAmount: String?,
        tipPayouts: List<ZBonDto.CreateTipPayoutRequestDto>,
        heldCapabilities: Set<Capability>,
        topUp: ZBonDto.ClosingTopUpRequestDto?,
    ): ZBonDto.ZBonResponseDto {
        // Resolved once for the whole request, above the retry loop and outside the transaction:
        // getDefaultCurrency() is suspend and reads a 30-minute cache, and the mappers below are
        // plain functions that must not become suspend.
        val currency = configManager.getDefaultCurrency()

        // The signer phase 1 resolved and committed with the closing — set once, right after phase 1,
        // and read only by `auditState` below, which runs after the block has returned successfully.
        var closingSigner: ClosingSigner.Signer? = null

        // The audit wraps the whole closing, the session-locked block included: its rows are written before the
        // lock is taken (none) or after it was released, never on the closing's pinned connection.
        return auditor.audited(
            AuditSpec(
                context = "createReport(employee=$employeeId)",
                employeeId = employeeId,
                entityType = "Z-report",
                operation = "CREATE_REPORT",
                deviceId = deviceId,
                // The Z-report this closing created. `id` is the `zbon` row's own primary key, from
                // `report.toResponseDto`; `zbonNummer` is the Z-Nr an auditor reads off the printed
                // closing and the DSFinV-K export, so it belongs in the label, not the id - it is
                // „aufsteigend, fortlaufend" per shop, and the primary key is what joins.
                auditEntity = { AuditEntityRef(id = it.id.toString(), name = "Z-Bon ${it.zbonNummer}") },
                // Which till signed the closing's cash movements — the signer phase 1 resolved and phase 2
                // signed under, never a second resolution (spec 2026-10-09 §2).
                auditState = { closingAuditState(it, closingSigner) },
            ),
        ) {
            // Read the TSE mode BEFORE opening the transaction, for the same reason the ERP config is
            // read early in KassenbuchServiceImpl.createSignedEntry: on a cache miss `getTseMode()`
            // takes `configMutex` and falls through to its own transaction, and nesting one transaction in
            // another is forbidden here. Acquiring a mutex while holding a DB connection is also a
            // lock-ordering hazard — and this transaction holds `FiscalLocks.CASH_LEDGER`, so stalling
            // inside it would block every Z-Bon and Kassenbuch write shop-wide.
            //
            // Hoisting above the retry also means a retried transaction sees ONE consistent mode rather
            // than re-reading mid-flight.
            val tseMode = configManager.getTseMode()

            // F58: the payouts the closing books inside itself, and the drawer count. Shape (400) and
            // authority (403) are checked first — nothing is read or written before they pass.
            val payoutPlan = ClosingTipPayoutPlan.parse(tipPayouts)
            payoutPlan.requireAuthorized(heldCapabilities)
            // F59 option A: a top-up needs cash payouts, so CASHBOOK_WRITE was just required with them
            // — the capability of every other Geldtransit.
            val closingTopUp = ClosingTopUp.parse(topUp, payoutPlan)
            val counted = countedAmount?.let { CashCountDifference.parseCounted(it) }

            // Spec 2026-10-09: which entries of this closing must be TSE-signed is known from the request
            // and the config, before anything is written. The aggregate is not one of them. A configured
            // daily Geldtransit counts even on a day that will move nothing — the conservative choice
            // keeps this decidable up front and equal to what GET /closing-readiness reports.
            //
            // The target is read HERE, outside the closing's transaction, like the TSE mode above: on
            // a cache expiry the config manager refreshes from the database and swallows a failed
            // SELECT, and on Postgres a failed statement aborts the transaction it ran in, so a read
            // inside the closing could doom it. The id is the one the closing books against.
            val configuredTransferTargetId = configManager.getCashBookTransferTargetId()
            val transferConfigured = dailyTransferConfigured(configuredTransferTargetId)
            val needsSigner =
                counted != null || payoutPlan.cashPayouts.isNotEmpty() || closingTopUp != null || transferConfigured

            // Everything else — open tables, open business, the payout limits — is checked INSIDE the
            // closing's transaction below, and the count, the payouts and the closing are all booked
            // in that same transaction (F58). A refusal or a failure anywhere therefore writes nothing:
            // no Kassendifferenz can be left outside a closing (E2E-2026-09-18 #8), and none can
            // assume payouts that were not booked. The count used to be booked first, in its own
            // transaction, behind a read-only precondition check; a table opened between that check
            // and the closing then left the count booked against a refused closing.

            val request =
                ClosingRequest(
                    employeeId = employeeId,
                    deviceId = deviceId,
                    payoutPlan = payoutPlan,
                    closingTopUp = closingTopUp,
                    counted = counted,
                    tseMode = tseMode,
                    transferConfigured = transferConfigured,
                    configuredTransferTargetId = configuredTransferTargetId,
                )

            // Phase 1: one REPEATABLE READ transaction under the session-level CASH_LEDGER lock, with the database retry
            // inside — create the Z-report and its Kassenbuch entries (without TSE), collect the TSE signing data. Lead
            // ruling 6 (A″): the in-closing Eigenbelege are forecast from reads, rendered before that transaction with no
            // lock held, and bound in it (PrerenderedClosing). CASH_LEDGER is taken at session level on the closing's own
            // connection BEFORE the transaction begins: on PostgreSQL a REPEATABLE READ snapshot is fixed when the
            // transaction's first statement starts, so a lock taken as that statement was granted only after the
            // snapshot, and a Kassenbuch writer that committed while the closing waited was invisible to it (duplicate
            // Beleg-Nr, a stale balance chain, a Kassenminus missed). Every other CASH_LEDGER taker keeps the
            // transaction-level lock: the two share one key. Once the bind has begun it runs to its commit or its
            // rollback (NonCancellable); a request cancelled before writes nothing.
            val phase1: ZBonCreationResult =
                prerenderedClosing.close(request, needsSigner) { binding -> phase1(request, needsSigner, currency, binding) }
            val endedSessionCards = phase1.endedSessionCards

            // Lead ruling Q2 (b): from the start of its locked phase-1 attempt (above) to the recorded outcome the
            // closing is not cancellable; a request cancelled mid-closing still completes, is signed and is audited
            // CREATE_REPORT SUCCESS. From the commit, the notifications, the Z-Bon PDF, the favourites refresh, phase 2's
            // signing (or queueing) of every in-closing entry and the in-closing audit rows all run even when the request
            // is cancelled (for example because the till's connection dropped), so a cancellation never leaves a
            // committed closing's signable entries PENDING with no queue row (FAIL mode still stops at a failed leg, as
            // without one). Phase 3 (the card terminals' end of day) stays cancellable and is skipped after a cancellation.
            //
            // Set as the block's last statement, like `committed`: should leaving the block ever resume into the cancelled
            // caller by throwing, the recorded outcome still stands and the closing still answers (and is audited) as done.
            var recorded: ZBonDto.ZBonResponseDto? = null
            val responseDto =
                try {
                    withContext(NonCancellable) {
                        // Phase 1 committed: only now may the floor plans learn that the closing freed those tables.
                        // A rolled-back close announces nothing.
                        endedSessionCards.forEach { NotificationService.notifyTableStatusUpdate(it) }

                        // Best-effort follow-ups, each in its own transaction now that the closing is committed —
                        // a failure here is logged and leaves the closing intact. Kept ahead of phase 2, where they
                        // ran before (inside phase 1), so nothing moves relative to the TSE signatures.
                        storeZBonReportBestEffort(phase1.responseDto, UUID.fromString(employeeId), phase1.zBonKassenbuchHeaderId)
                        refreshFavouritesBestEffort(phase1.responseDto.id)

                        // Phase 2: TSE signing (outside the transaction — prevents orphaned TSE transactions on DB rollback)
                        val clientId = phase1.signer?.clientId
                        closingSigner = phase1.signer

                        try {
                            // F59: the top-up's Ladenkasse leg, booked before the payouts it covers.
                            phase1.topUpLegSigning?.let { leg ->
                                tseSigner.sign(
                                    headerId = leg.headerId,
                                    belegNr = leg.belegNr,
                                    processData = leg.processData,
                                    processType = leg.processType,
                                    clientId = leg.clientId,
                                )
                            }

                            // F58: the in-closing tip payouts, in booking order after the aggregate — same signer,
                            // same FAIL/QUEUE decision, same client as every other entry of this closing.
                            phase1.tipPayouts.forEach { payout ->
                                tseSigner.sign(
                                    headerId = payout.headerId,
                                    belegNr = payout.belegNr,
                                    processData = payout.processData,
                                    processType = payout.processType,
                                    clientId = clientId ?: error("closing movements were booked without a signer"),
                                )
                            }

                            // F58: the dialog's Kassendifferenz, booked after the payouts.
                            phase1.cashCount?.let { count ->
                                tseSigner.sign(
                                    headerId = count.headerId,
                                    belegNr = count.belegNr,
                                    processData = count.processData,
                                    processType = count.processType,
                                    clientId = clientId ?: error("closing movements were booked without a signer"),
                                )
                            }

                            // Then the daily Geldtransit's Ladenkasse leg — after the aggregate, so the TSE's
                            // signature counters follow the Kassenbuch's booking order. Same signer, same decision.
                            phase1.transferLegSigning?.let { leg ->
                                tseSigner.sign(
                                    headerId = leg.headerId,
                                    belegNr = leg.belegNr,
                                    processData = leg.processData,
                                    processType = leg.processType,
                                    clientId = leg.clientId,
                                )
                                logger.info(
                                    "ZBonServiceImpl.createReport: TSE signing completed for Geldtransit leg KB-{}",
                                    leg.belegNr,
                                )
                            }
                        } finally {
                            // Committed payouts are audited whatever phase 2 did — exactly the row a payout after
                            // the closing writes, so the trail does not depend on which dialog paid the tip.
                            phase1.tipPayouts.forEach { auditTipPayout(it, phase1.responseDto.id, employeeId, deviceId) }
                            phase1.tipSettlements.forEach { auditTipSettlement(it, phase1.responseDto.id, employeeId, deviceId) }
                        }

                        phase1.responseDto.also { recorded = it }
                    }
                } catch (e: CancellationException) {
                    recorded ?: throw e
                }

            // Phase 3: Card terminal daily closing (if ZVT enabled) — best-effort, and skipped when the request was
            // cancelled: the closing's outcome is recorded above, and a terminal's end of day is never owed by it.
            if (!currentCoroutineContext().isActive) {
                logger.info("ZBonServiceImpl.createReport: request cancelled after Z-Bon {}; card terminal settlement skipped", responseDto.id)
            } else if (configManager.isZvtEnabled()) {
                try {
                    val terminals = cardTerminalService.getAvailableTerminals()
                    for (terminal in terminals) {
                        try {
                            cardSettlementService.executeSettlement(terminal.id, responseDto.id)
                            logger.info(
                                "ZBonServiceImpl.createReport: card terminal settlement completed for: {}",
                                terminal.name,
                            )
                        } catch (e: CancellationException) {
                            // The request was cancelled: stop settling terminals, as the check before this phase does
                            // (follow-up 24, M6). The closing is already recorded.
                            throw e
                        } catch (e: Exception) {
                            logger.error(
                                "ZBonServiceImpl.createReport: card terminal settlement failed for: {}",
                                terminal.name,
                                e,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error("ZBonServiceImpl.createReport: card terminal settlement phase failed", e)
                }
            }

            responseDto
        }
    }

    /** What phase 1 hands the outcome after its commit. */
    private data class ZBonCreationResult(
        val responseDto: ZBonDto.ZBonResponseDto,
        /** The closing's own Kassenbuch entry, which the Z-Bon PDF is linked to after the commit. */
        val zBonKassenbuchHeaderId: Long,
        /** Who signs this closing's movements, and why; null when it has none (the aggregate is never signed). */
        val signer: ClosingSigner.Signer?,
        /** The daily Geldtransit's Ladenkasse leg, when a transfer was booked — signed in phase 2 too. */
        val transferLegSigning: CashBookTransferServiceImpl.LegSigningData?,
        /** F59: the top-up's Ladenkasse leg (CASH_TRANSFER_IN), when one was booked — signed right after the aggregate. */
        val topUpLegSigning: CashBookTransferServiceImpl.LegSigningData?,
        /** F59: the bank/payroll settlements recorded in this closing — nothing to sign, audited only. */
        val tipSettlements: List<ClosingTipPayoutBooker.Settled>,
        /** The employee-tip payouts booked in this closing (F58) — signed in phase 2 under [signer]. */
        val tipPayouts: List<ClosingTipPayoutBooker.Booked>,
        /** The drawer count's Kassendifferenz booked in this closing, or null (no count / exact drawer). */
        val cashCount: ClosingCashCountBooker.Booked?,
        /** Cards for the item-less sessions the closing ended (ClosingTableRelease), announced only after the commit. */
        val endedSessionCards: List<NotificationDto.TableStatusUpdateDto>,
    )

    /**
     * The closing's phase 1, non-suspend, in the one locked REPEATABLE READ transaction [PrerenderedClosing] opens: the
     * `zbon` row, its summaries and stamps, the aggregate and every in-closing entry, the sweep and the reply. [binding]
     * gives the booking instant (read after the refusals that insert nothing, before the first insert) and the
     * Eigenbelege rendered before the transaction.
     */
    private fun phase1(
        request: ClosingRequest,
        needsSigner: Boolean,
        currency: String,
        binding: PrerenderedClosing.Binding,
    ): ZBonCreationResult {
        val employeeId = request.employeeId
        logger.debug("ZBonServiceImpl.createReport: creating new Z-report for employee={}", employeeId)

        val closer =
            employees.getEmployeeById(UUID.fromString(employeeId))
                ?: throw PosException(
                    PosErrorCode.EMPLOYEE_NOT_FOUND,
                    HttpStatusCode.NotFound,
                    "Employee not found: $employeeId",
                )

        val shop =
            shops.first()
                ?: throw PosException(
                    PosErrorCode.RESOURCE_NOT_FOUND,
                    HttpStatusCode.NotFound,
                    "Shop info not found",
                )

        val endedSessionCards = tableRelease.release()

        // Fail fast, before the report row exists: a refusal must not consume a Z-number or
        // book a difference. Only a closing with cash movements needs a signer.
        val signer: ClosingSigner.Signer? =
            if (needsSigner) {
                ClosingSigner.require(terminalRepository, request.deviceId, request.tseMode, cashBookRecords.fiscalBookFor(shop.shopId))
            } else {
                null
            }
        val signingClientId: String? = signer?.clientId

        // Fail-fast BEFORE creating the report row: a failed attempt must not burn the
        // zbon_id BIGSERIAL, and must not do the work of building a closing that is
        // then thrown away. Note Z_NR itself is NOT at risk — zbonNummer is computed
        // as max(zbon_nummer) + 1 inside this transaction (ZBonOpening), so a
        // rolled-back attempt recomputes the same number; „aufsteigend, fortlaufend"
        // (audit H5) is preserved by that computation, not by this gate.
        // The authoritative sweep below still re-checks after the row is opened.
        // Shared with ShopInfoServiceImpl's Tz. 3.2 closing duty — one predicate, two
        // polarities. See OpenBusinessCheck.
        if (!openBusiness.hasOpenBusiness(CashScope.FISCAL_ONLY)) {
            logger.warn("ZBonServiceImpl.createReport: nothing open to close for Z-report")
            throw PosException(
                PosErrorCode.ZBON_NOTHING_TO_CLOSE,
                HttpStatusCode.BadRequest,
                "No open business to close for Z-report",
            )
        }

        // Lead ruling 6 (A″) with Q5 (b): the closing's ONE booking instant, read here, before the first insert. Its forecast of
        // the in-closing Eigenbelege is re-derived at it and compared with the one rendered before this transaction; a
        // difference rolls back now, when only the table release's UPDATEs ran, so nothing is burned. The aggregate's
        // belegDatum and every Beleg-Nr the closing issues are of this instant.
        val bound = binding.bookingInstant()
        val at = bound.at

        val opened =
            try {
                closingRows.opening.open(employeeId = closer.id, shop = shop, boundAt = bound)
            } catch (e: ZBonPeriodOverlapException) {
                // NEW-25: the overlap guard is a business refusal, not a crash. Nothing was
                // written yet, so the transaction rolls back clean.
                throw PosException(
                    PosErrorCode.ZBON_PERIOD_OVERLAP,
                    HttpStatusCode.Conflict,
                    e.message ?: "Z-report already exists for overlapping period",
                )
            }
        // The row as stored; its order and voucher windows and the reply's created_at take the clock's values (OpenedZBon).
        val zBon = opened.stored
        logger.info("ZBonServiceImpl.createReport: created new Z-report with id={}", zBon.id)

        // Validate kassenbuch balance consistency early (fail-fast before expensive processing).
        //
        // Selected by id ALONE — deliberately no `createdAt less report.startTime` window.
        // `currentBalance` is a running balance carried forward in id order, so an
        // independent ordering by `createdAt` only has to disagree ONCE to read the wrong
        // row, and it does, systematically: the previous closing's own aggregate entry is
        // written inside that closing, and V78 then realigns its `created_at` to the
        // TSE-attested signature time — which is stamped in phase 2, AFTER phase 1 set
        // `endTime`. Since the next period's `startTime` IS that `endTime`
        // (ZBonPeriods), the aggregate entry falls on the far side of a strict
        // `less` and the gate read the second-to-last entry, refusing every closing with a
        // "Kassenbuch balance mismatch" the operator cannot clear.
        //
        // No window is needed to be correct: this runs BEFORE the closing writes any entry
        // of its own, and `isLocked` already means "swept by a previous closing", so the
        // highest-id locked entry IS the last entry of the previous period. Entries booked
        // since then are unlocked and rightly excluded — they are what this closing sweeps.
        //
        // FISCAL books only (T9-1). `currentBalance` runs PER cash book, and `isLocked`
        // is not the Z-Bon's alone: a Tresor's own Kassensturz (CashBookCloseServiceImpl)
        // locks the Tresor's entries too. Across all books, the highest-id locked entry
        // after a Tresor count is that Tresor's last entry, so the gate compared the
        // Tresor's balance with the Ladenkasse's closing balance and refused every
        // Z-Bon from then on — the operator could not clear it, because only a Z-Bon
        // locks fiscal entries. `closingBalance` is the fiscal book's balance (the sweep
        // below collects fiscal entries only), so the comparison must read the fiscal
        // book's running balance: the fiscal books the sweep collects (`fiscalIds()`, the
        // same `is_fiscal` set as `fiscalCashBookIds()`).
        // The gate is the forecast's own check (ClosingEigenbelegForecaster.requireBalanceContinues), one spelling.
        val lastClosingBalance = forecaster.requireBalanceContinues(zBon.zbonNummer)

        // Find all bills after report start time without zBonId (including training)
        val allBills = drawer.unclosedBills(zBon.startTime)

        // Deliberately NOT rejected when empty (round-7 C9). A day with Kassenbuch
        // movement but no sales — a Privateinlage, a Barausgabe, a Geldtransit — is
        // business that must be closable: the widened OpenBusinessCheck now makes such
        // an entry block a fiscal Stammdaten edit, so a closing that refused to sweep
        // it would leave the operator with no way out of the Tz. 3.2 closing duty.
        //
        // Rejecting HERE was the wrong PLACE regardless: "nothing to close" is one
        // decision and belongs in one gate, before the report row is built, not split
        // across two predicates that disagree about what business is.
        //
        // It did NOT, however, burn a Z_NR: zbonNummer is not a sequence — ZBonOpening
        // computes max(zbon_nummer) + 1 inside the transaction, so a rolled-back refusal
        // recomputes the identical number. What rolls forward is the zbon_id BIGSERIAL,
        // which is not the fiscal field. The fail-fast gate above is still worth having
        // for the reason stated there; it just isn't holding back a Z_NR.
        if (allBills.isEmpty()) {
            logger.info("ZBonServiceImpl.createReport: no bills in period — closing Kassenbuch movement only")
        }

        val (trainingBills, realBills) = allBills.partition { it.isTraining }

        closingRows.bills.stampZBon(allBills.map { it.id }, zBon.id)

        val trainingRevenue = trainingBills.sumOf { it.billAmount.toBigDecimal() - it.promotionAmount.toBigDecimal() }

        val activeBills = drawer.activeBills(realBills)
        // 4c-2c: a clearing Bill takes money for a sale ALREADY booked, so it is not
        // revenue and the drawer derivation cannot express it (netCashAmount removes the
        // non-cash part OF REVENUE, and a clearing contributes none). Split it out here and
        // handle it explicitly below: exclude it from revenue, add only its cash leg to the
        // drawer, and record its gross separately as totalReceivableCleared.
        val clearingBills = drawer.clearingBills(activeBills)
        val saleBills = drawer.saleBills(activeBills)

        val stornoBills = realBills.filter { it.deletedBillId != null }
        val cancelledOriginals = realBills.filter { it.deletingReason != null && it.deletedBillId == null }
        val refundAmount = stornoBills.sumOf { it.paidAmount.toBigDecimal() }.negate()
        // "davon Zahlartwechsel": the Stornos of a Storno + Neubuchung stay in the fiscal
        // refund figure above and are broken out here, because they refund nothing.
        val rebookStornos = stornoBills.filter { it.stornoReason == StornoReason.ZAHLARTWECHSEL }
        val rebookStornoAmount = rebookStornos.sumOf { it.paidAmount.toBigDecimal() }.negate()

        if (cancelledOriginals.size != stornoBills.size) {
            logger.warn(
                "ZBonServiceImpl.createReport: cancelled originals count ({}) != storno bills count ({}), possible data inconsistency",
                cancelledOriginals.size,
                stornoBills.size,
            )
        }

        // Batch-fetch per-bill children ONCE (vat details, payments). Bills are iterated in
        // id order, per-bill rows are ordered by id, grouping keys are first-encounter and the
        // BigDecimal arithmetic is exact (Q4: the order base, formerly read on H2, now on every engine).
        val activeBillIds = activeBills.map { it.id }
        val vatDetailsByBill = drawer.vatDetailsByBill(activeBills)
        val paymentsByBill = drawer.paymentsByBill(activeBills)

        // F58 — the BINDING payout check: under the advisory lock, against the very
        // bills whose employee summaries this closing writes below. A refusal here rolls
        // back the whole closing; the up-front check makes it unreachable short of a race.
        request.payoutPlan.requireWithin(openPeriodTips.of(activeBills, paymentsByBill))

        // Pfand split (spec 2026-07-09 §2.1): billed items of the SAME activeBills the
        // vatGroups derive from (storno-consistent by exclusion), with their products read
        // in one batch.
        val pfandByRate = closingRows.pfandByRate(activeBillIds)

        closingRows.summaries.insertTaxGroups(
            ClosingTaxGroups.of(activeBills, vatDetailsByBill).map { group ->
                NewTaxGroup(
                    zBonId = zBon.id,
                    vatId = group.vatId,
                    netAmount = group.netAmount,
                    vatAmount = group.vatAmount,
                    grossAmount = group.grossAmount,
                )
            },
        )

        val paymentCurrencyGroup = activeBills.flatMap { paymentsByBill[it.id].orEmpty() }.groupBy { it.currency }
        closingRows.summaries.insertPaymentSummaries(
            paymentCurrencyGroup.flatMap { (currency, payments) ->
                payments.groupBy { it.paymentTypeId }.map { (paymentTypeId, paymentList) ->
                    NewZBonPaymentSummary(
                        zBonId = zBon.id,
                        paymentTypeId = paymentTypeId,
                        currency = currency,
                        amount = paymentList.sumOf { it.amount.toBigDecimal() },
                    )
                }
            },
        )

        val billsByEmployee = activeBills.groupBy { it.employeeId }
        // By the bills' stored tipRecipient, not the closer's current role, so the
        // owner tip agrees with the VAT rows and DSFinV-K after a role change.
        val adminTipTotal = ZBonOwnerTipRule.ownerTips(activeBills)

        billsByEmployee.forEach { (emp, employeeBills) ->
            // Employee tips only: the owner tip is carried by adminTip alone.
            val tipSum = ZBonOwnerTipRule.employeeTips(employeeBills)
            // Sale bills only, like totalPosRevenue below: a receivable the employee
            // collected is not their turnover, so the rows (+ the owner tip) add up
            // to the Umsatz. Its payment stays in the breakdown — the money came in.
            val revenueSum = ZBonRevenueRule.saleRevenue(drawer.saleBills(employeeBills))

            // One clock read per summary row, in employee first-encounter order.
            val summaryId =
                closingRows.summaries.insertEmployeeSummary(
                    NewEmployeeZBonSummary(
                        zBonId = zBon.id,
                        employeeId = emp,
                        tips = tipSum,
                        totalRevenue = revenueSum,
                        createdAt = currentTimeStamp(),
                    ),
                )

            closingRows.summaries.insertBreakdowns(
                employeeBills
                    .flatMap { paymentsByBill[it.id].orEmpty() }
                    .groupBy { Pair(it.paymentTypeId, it.currency) }
                    .map { (key, payments) ->
                        NewEmployeeZBonPaymentBreakdown(
                            summaryId = summaryId,
                            paymentTypeId = key.first,
                            currency = key.second,
                            amount = payments.sumOf { it.amount.toBigDecimal() },
                        )
                    },
            )
        }

        // saleBills, not activeBills: a clearing's billAmount is not turnover (§6).
        val totalRevenue = ZBonRevenueRule.saleRevenue(saleBills)
        val totalReceivableCleared = clearingBills.sumOf { it.billAmount.toBigDecimal() }
        val totalDiscounts = activeBills.sumOf { it.discountAmount.toBigDecimal() + it.promotionAmount.toBigDecimal() }

        // Per-promotion breakdown: count + total per promotion granted in this closing.
        // Scoped to the same bills as the revenue (DrawerCashDerivation.activeBills): a
        // stornoed original keeps its bill_promotion row while its Storno carries none,
        // so counting every bill of the closing reported a reversed sale's discount as
        // granted — and a Zahlartwechsel, whose Neubuchung re-applies it, twice. Reduced in
        // Kotlin, never summed in SQL (Decision 11); read after the bills were stamped above.
        val promotionTotals = ZBonPromotionTotals.of(closingRows.promotions.ofClosing(zBon.id))

        val totalPromotionDeducted = promotionTotals.fold(BigDecimal.ZERO) { sum, total -> sum + total.totalDeducted }
        // One clock read per promotion row, in group order.
        closingRows.summaries.insertPromotionSummaries(
            promotionTotals.map { total ->
                NewZBonPromotionSummary(
                    zBonId = zBon.id,
                    promotionId = total.promotionId,
                    promotionName = total.promotionName,
                    discountType = total.discountType,
                    timesApplied = total.timesApplied,
                    totalDeducted = total.totalDeducted,
                    createdAt = currentTimeStamp(),
                )
            },
        )

        val allCancellations = closingRows.cancellations.unclosedCreatedAfter(zBon.startTime)
        closingRows.cancellations.stampZBon(allCancellations.map { it.id }, zBon.id)

        // Claim every still-unlinked order up to this closing's window end — including
        // ones OLDER than its start, which is the point: an order left in a gap because
        // a previous closing never ran would otherwise stay unattributed and vanish from
        // the export (it is inside the export's overall window but covered by no
        // closing). The next closing that runs adopts it, exactly as a late bill lands
        // in the closing that finds it, so a TSE-signed AVBestellung is never lost.
        val unlinkedOrders = closingRows.orders.unlinkedIdsUpTo(opened.endTime)
        closingRows.orders.stampZBon(unlinkedOrders, zBon.id)
        if (unlinkedOrders.isNotEmpty()) {
            logger.info(
                "ZBonServiceImpl.createReport: attached {} order(s) to closing {}",
                unlinkedOrders.size,
                zBon.zbonNummer,
            )
        }
        val realCancellations = allCancellations.filter { !it.isTraining }
        // The cancelled lines in ONE read; each cancellation counts its line's final price.
        val cancelledItems = closingRows.orderItems.findByIds(realCancellations.map { it.orderItemId }).associateBy { it.id }
        val cancelledAmount =
            realCancellations.sumOf { cancellation ->
                checkNotNull(cancelledItems[cancellation.orderItemId]) {
                    "cancellation ${cancellation.id} names the missing order item ${cancellation.orderItemId}"
                }.finalPrice.toBigDecimal()
            }

        closingRows.vouchers.stampZBon(closingRows.vouchers.unclosedIdsCreatedIn(zBon.startTime, opened.endTime), zBon.id)

        // Reversed redemptions (storno / payment change) are excluded: their money did not
        // stay redeemed, and the rest of the report already excludes storno'd bills. They
        // keep zBonId = null permanently — the redeemedAt window never matches a later report.
        closingRows.redeems.stampZBon(closingRows.redeems.standingUnclosedIdsIn(zBon.startTime, opened.endTime), zBon.id)

        // The report's figures. The sweep's four (expenses, cash revenue, closing balance, end time)
        // are still the opening's here; the sweep below writes them, onto these same figures.
        val reportTotals =
            ZBonTotals(
                cancelledAmount = cancelledAmount,
                refundAmount = refundAmount,
                stornoBillCount = stornoBills.size,
                rebookStornoCount = rebookStornos.size,
                rebookStornoAmount = rebookStornoAmount,
                trainingRevenue = trainingRevenue,
                trainingBillCount = trainingBills.size,
                totalReceivableCleared = totalReceivableCleared,
                totalPosRevenue = totalRevenue + adminTipTotal,
                adminTipRevenue = adminTipTotal,
                totalDiscounts = totalDiscounts,
                totalPromotions = totalPromotionDeducted,
                openingBalance = lastClosingBalance,
                expenses = zBon.expenses,
                cashRevenue = zBon.cashRevenue,
                closingBalance = zBon.closingBalance,
                endTime = opened.endTime,
            )
        // Guard: the sweep below writes these figures again, all seventeen columns from this same
        // `reportTotals` with only its four sweep figures replaced. No statement between here and that
        // second `setTotals` may write any other of the seventeen columns of this `zbon` row, or the
        // second write silently puts this earlier value back.
        zBonRecords.setTotals(zBon.id, reportTotals)

        // Create ONE kassenbuch entry for the entire Z-Bon WITHOUT TSE signing.
        // TSE signing happens in Phase 2 after the DB transaction commits.
        val belegDatum = ClosingLedgerSimulation.belegDatumOf(at)

        // The drawer derivation is SHARED with the pre-closing cash count
        // (KassenbuchServiceImpl.recordCashCount compares the drawer against
        // book + these takings), so it is one definition, not a copy: 4c-2c's
        // clearing rules — non-cash tender over SALE bills only, a cash clearing
        // added back — live in DrawerCashDerivation.
        val takings = drawer.derive(activeBills, vatDetailsByBill, paymentsByBill, invoices::originalBillIdOfClearing)
        val netCashAmount = takings.netCashAmount

        // The aggregate entry lands in the fiscal book, so its number must come
        // from that book's series — resolved once and reused below.
        val fiscalBookId = cashBookRecords.fiscalBookFor(shop.shopId).id
        val zBonBelegNr = kassenbuchWriter.nextBelegNr(fiscalBookId, at)

        val zBonHeaderData =
            KassenbuchDto.KassenbuchData(
                entryType = KassenbuchEntryType.CASH_SALE,
                belegNr = zBonBelegNr,
                vorzBetrag = netCashAmount.toPlainString(),
                belegDatum = belegDatum,
                belegtext = "ZBon Nr. ${zBon.zbonNummer}",
                isZbonAggregate = true,
                cashBookId = fiscalBookId,
            )

        // The aggregate's lines, from the closing's tax groups as just inserted, in id order (ClosingAggregateLines: the one
        // definition the forecast of the Eigenbelege shares).
        val allLineItems =
            ClosingAggregateLines.of(
                closingRows.summaries.taxGroupsOf(zBon.id).map { ClosingTaxGroups.Group(it.vatId, it.netAmount, it.vatAmount, it.grossAmount) },
                closingRows.vats.findAll(),
                pfandByRate,
                takings,
            )

        // Not a Geschäftsvorfall: it restates sales each bill already signed (AEAO zu § 146a
        // Nr. 1.11.2; spec 2026-10-09). The row stays — the running balance needs it — but it
        // creates no TSE transaction, so it is written NOT_APPLICABLE. It never reaches DSFinV-K
        // (`!isZbonAggregate`). Its `zbon_id` is set by the sweep below, like every entry it locks.
        val zBonKassenBuchEntry =
            kassenbuchWriter.create(
                KassenbuchEntryDrafts.of(
                    shopId = shop.shopId,
                    employeeId = closer.id,
                    header = zBonHeaderData,
                    lines = allLineItems,
                    status = TseSigningStatus.NOT_APPLICABLE,
                ),
            )

        // F58: the employee-tip payouts handed out in this closing. Booked HERE — after the
        // aggregate whose EMPLOYEE_TIP line credits the tips to the Durchlaufende-Posten
        // account, before the Geldtransit and the sweep — so each is an unlocked fiscal
        // entry the sweep below locks into THIS closing, and the TSE signs them in booking
        // order: aggregate, payouts, Geldtransit leg. Each one is a CASH_WITHDRAWAL,
        // bucketed as an expense, so it lowers closingBalance but not the transfer amount
        // (which sums revenues only). Same transaction as the closing: they commit with
        // it or not at all (ClosingTipPayoutBooker).
        val payoutPlan = request.payoutPlan
        val closingTopUp = request.closingTopUp
        ClosingAggregateLines.requirePayableTips(allLineItems, payoutsRequested = !payoutPlan.isEmpty, zbonNummer = zBon.zbonNummer)
        val fiscalBook = cashBookRecords.fiscalBookFor(shop.shopId)

        // F59 option A: the top-up from another book, booked BEFORE the payouts it covers,
        // through the ordinary transfer legs and their Kassenminus guard on the source.
        val topUpLegs =
            closingTopUp?.book(
                transferService = cashBookTransferService,
                books = cashBookRecords,
                fiscalBook = fiscalBook,
                operatorId = closer.id,
                belegDatum = belegDatum,
                zbonNummer = zBon.zbonNummer,
                at = at,
                eigenbelege = binding.eigenbelege,
            )

        // F59 — the Kassenminus guard for the cash payouts, under the closing's lock. The
        // aggregate and the top-up are booked, so the fiscal book's balance IS the drawer:
        // the takings are already in it (BOOKED_BY_CLOSING). Refused → nothing is written.
        KassenminusGuard.requireCovered(
            kassenbuchRecords,
            fiscalBook,
            payoutPlan.cashTotal,
            KassenminusGuard.Takings.BOOKED_BY_CLOSING,
            drawer::unbookedCashTakings,
        )

        val payoutClosing =
            ClosingTipPayoutBooker.Closing(
                zBonId = zBon.id,
                zbonNummer = zBon.zbonNummer,
                shopId = shop.shopId,
                operatorId = closer.id,
                fiscalBookId = fiscalBookId,
                belegDatum = belegDatum,
                at = at,
            )
        val bookedTipPayouts = closingTipPayoutBooker.book(payoutPlan, payoutClosing, binding.eigenbelege)
        // F59 option C: bank/payroll settlements — rows only, no Kassenbuch entry, no cash.
        val recordedSettlements = closingTipPayoutBooker.recordSettlements(payoutPlan, payoutClosing)

        // F58: the drawer count of the closing dialog, booked HERE — after the aggregate and
        // the payouts, so the fiscal book's balance at this point IS the drawer the
        // operator counted (book + takings − tips handed out), and before the Geldtransit
        // and the sweep, so its difference is swept into THIS closing (and, a surplus
        // being revenue, travels to the safe as the count always did). Same transaction:
        // a refused closing writes no difference.
        val bookedCashCount =
            request.counted?.let {
                closingCashCountBooker.book(
                    ClosingCashCountBooker.Count(
                        counted = it,
                        takings = netCashAmount,
                        tipPayouts = payoutPlan.cashTotal,
                        topUp = closingTopUp?.amount ?: BigDecimal.ZERO,
                    ),
                    ClosingTipPayoutBooker.Closing(
                        zBonId = zBon.id,
                        zbonNummer = zBon.zbonNummer,
                        shopId = shop.shopId,
                        operatorId = closer.id,
                        fiscalBookId = fiscalBookId,
                        belegDatum = belegDatum,
                        at = at,
                    ),
                    binding.eigenbelege,
                )
            }

        // The daily Geldtransit (Task 4, 2026-08-08-zbon-auto-transfer.md): today's
        // takings move to the safe as part of the closing, when a transfer target is
        // configured. Booked HERE — after the aggregate CASH_SALE entry above, so it
        // is already among the fiscal book's unlocked rows, and BEFORE the untouched
        // sweep below, so that SAME sweep locks the fiscal (Ladenkasse) leg, attributes
        // it to this closing, and buckets it into `transfers` rather than
        // `revenues`/`expenses` (ZBonServiceImpl's own A2 fix, above this block in the
        // file history). A leg created AFTER the sweep would be stranded
        // is_locked=false forever — under CashScope.ALL_BOOKS that permanently blocks
        // Stammdaten edits, with no unlock/delete/repair path (see
        // ZBonCreateReportStrandedEntryTest for the general shape of that failure).
        //
        // The transfer amount must be the closing's cash revenue, but the stored `cash_revenue`
        // itself is not assigned until the sweep runs below (it is one of the sweep's
        // own outputs — the CASH_SALE entry just created is itself one of the rows that
        // sweep sums). It is nonetheless DETERMINED at this point: this transaction holds
        // FiscalLocks.CASH_LEDGER under REPEATABLE_READ, so no concurrent writer can add
        // another unlocked fiscal entry, and the only rows this block is about to insert
        // are the two transfer legs — which the sweep's bucketing below routes to
        // `transfers`, never to `revenues`. So recomputing the sweep's revenue predicate
        // HERE, before creating the legs, yields exactly the value `cash_revenue`
        // will hold once the untouched sweep assigns it below.
        //
        // Built ONCE here and reused by the transfer amount, the sweep, and the
        // sweep's post-condition — see the R7-D9 comment further down: those two
        // predicates must remain the SAME set, or a Tresor-shaped gap between them
        // strands an entry and wedges every future closing. Hoisted above the
        // transfer so all three share one list rather than three lookups that can
        // drift. A transfer leg does not change which books are fiscal, so
        // computing it before the legs exist is safe.
        val fiscalBookIds = cashBookRecords.fiscalIds()

        // Kept for phase 2: the Ladenkasse leg is a fiscal entry the closing must sign.
        var dailyTransferLegs: CashBookTransferServiceImpl.TransferLegs? = null
        // Gated on the SAME up-front decision that sized needsSigner: a target that became
        // usable after it was computed must not be booked unsigned.
        val transferTargetId = if (request.transferConfigured) request.configuredTransferTargetId else null
        if (transferTargetId != null) {
            val targetBook = cashBookRecords.findById(transferTargetId)
            // isActive: a deactivated book must not receive cash. !isFiscal: a
            // mis-set key must not make the Ladenkasse transfer to itself.
            if (targetBook != null && ClosingCashTransfer.isUsableTarget(targetBook)) {
                // The SAME query and the SAME bucketing the sweep uses below —
                // one definition, not a copy. The amount cannot simply read
                // the closing's cash revenue: that is computed inside the sweep, which must
                // run AFTER these legs exist, so at this point it is still unset.
                // Sharing the helpers is what keeps this equal to what the sweep
                // will compute; two hand-written copies would drift the first time
                // the bucketing changes, exactly as it did when a Geldtransit
                // stopped counting as an expense.
                val pendingCashRevenue =
                    ClosingKassenbuchBuckets.of(kassenbuchRecords.unsweptInBooks(fiscalBookIds).map { it.entryType to it.totalAmount }).revenues
                // F58: less the tips paid out in this closing — that cash left with the
                // staff, so the drawer ends at its float. One rule: ClosingCashTransfer.
                // F59: plus the top-up (a NEUTRAL transfer, so not in the revenues), and
                // never more than the drawer holds.
                val transferAmount =
                    ClosingCashTransfer.amount(
                        ClosingCashTransfer.Inputs(
                            cashTakings = pendingCashRevenue,
                            cashTipPayouts = payoutPlan.cashTotal,
                            topUp = closingTopUp?.amount ?: BigDecimal.ZERO,
                            drawerBalance = kassenbuchRecords.currentBalance(shop.shopId, fiscalBook.id),
                        ),
                    )

                // A zero-takings day books nothing rather than a 0,00 EUR transfer.
                if (transferAmount.signum() > 0) {
                    // The Z-Bon PDF (this closing's natural Beleg for the transfer) is
                    // rendered only after the commit, so both legs carry an Eigenbeleg of their
                    // own, rendered before this transaction from the closing's forecast.
                    dailyTransferLegs =
                        cashBookTransferService.createTransferLegsInTransaction(
                            fromBook = fiscalBook,
                            toBook = targetBook,
                            amount = transferAmount,
                            belegDatum = belegDatum,
                            employeeId = closer.id,
                            transferId = UUID.randomUUID().toString(),
                            note = ClosingCashTransfer.noteOf(zBon.zbonNummer),
                            belegtextForToLeg = ClosingCashTransfer.TARGET_LEG_BELEGTEXT,
                            takings = KassenminusGuard.Takings.BOOKED_BY_CLOSING,
                            at = at,
                            eigenbelege = binding.eigenbelege,
                        )
                }
            }
        }

        // Sweep EVERY still-unlocked entry — the SAME set the post-condition below
        // guards — not an id window above the last locked entry (round-8 R7-D9). The
        // post-condition counts `isLocked eq false` GLOBALLY; an id-bounded sweep locks
        // a NARROWER set, so a single entry stranded BELOW the watermark (produced by
        // the createSignedEntry-vs-createReport REPEATABLE_READ race: an entry committed
        // after this closing pinned its snapshot has a low id but is invisible to the
        // sweep) is never re-swept yet always counted — bricking this and every FUTURE
        // closing with "not locked" forever, and there is no unlock/delete/repair path.
        // Sweeping exactly what the post-condition checks makes the two provably agree, so
        // a stranded entry is HEALED into the next closing instead of wedging the shop.
        // (An entry committed AFTER this snapshot is invisible to both the sweep and the
        // post-condition, so it is correctly left for the next closing — not stranded.)
        // Fiscal books only. A Tresor is not an elektronisches
        // Aufzeichnungssystem, so its cash is neither this closing's business
        // nor part of the Kassenbestand — it is closed by its own Kassensturz.
        // With one fiscal book this list is every book, so the predicate below
        // selects exactly the rows it selected before cash books existed.
        //
        // Built ONCE and reused for both the sweep and the post-condition below —
        // see the R7-D9 comment: the two predicates must remain the SAME set, or a
        // Tresor-shaped gap between them strands an entry and wedges every future
        // closing.
        // Same read the transfer block above used, so the two see the same set — this one simply
        // runs later and therefore also picks up the legs it created.
        val kassenbuchHeaders = kassenbuchRecords.unsweptInBooks(fiscalBookIds)

        val totals = ClosingKassenbuchBuckets.of(kassenbuchHeaders.map { it.entryType to it.totalAmount })
        // The sweep's four figures, written onto the figures above: they sum the aggregate, the
        // in-closing entries and the legs, so they are known only here, where base assigned them
        // too, and the end time is read from the clock here, as base read it.
        val closingEndTime = currentTimeStamp()
        // Rewrites all seventeen columns from `reportTotals` (see the guard at the first `setTotals`).
        zBonRecords.setTotals(
            zBon.id,
            reportTotals.copy(
                expenses = totals.expenses,
                cashRevenue = totals.revenues,
                closingBalance = lastClosingBalance + totals.expenses + totals.revenues + totals.transfers,
                endTime = closingEndTime,
            ),
        )

        // Locks every swept entry and attributes to this closing each that names none yet (the
        // aggregate included); the post-condition counts over the SAME books.
        kassenbuchRecords.sweepIntoZBon(kassenbuchHeaders.map { it.id }, zBon.id)
        val unLockedCount = kassenbuchRecords.countUnlockedInBooks(fiscalBookIds)
        if (unLockedCount > 0) {
            throw validationFailed("Some kassenbuch entries are not locked - cannot create Z-report")
        }

        closingRows.sessions.stampZBon(closingRows.sessions.completedUnclosedIds(), zBon.id)

        logger.info(
            "ZBonServiceImpl.createReport: successfully created Z-report {} with total revenue={}",
            zBon.id,
            totalRevenue,
        )

        // The reply as the stored closing reads, in this transaction after the sweep (so its entries
        // carry `isLocked = true`), with `created_at` and `end_time` as the clock gave them: the
        // column may hold fewer digits (PostgreSQL keeps microseconds), and base replied from the
        // closing it held in memory.
        val stored = checkNotNull(zBonRecords.findById(zBon.id)) { "closing ${zBon.id} is missing after its sweep" }
        val zbonResponseDto =
            views
                .load(
                    stored.copy(createdAt = opened.createdAt, endTime = closingEndTime),
                    withKassenbuch = true,
                    withTipPayouts = true,
                ).toResponseDto(currency)

        // The Z-Bon PDF and the favourites recalculation are NOT done here: both are
        // best-effort and run after this transaction has committed (storeZBonReportBestEffort,
        // refreshFavouritesBestEffort). Caught inside this transaction, a failed statement
        // of theirs aborted it on Postgres, and pgjdbc then turned the COMMIT into a silent
        // ROLLBACK: the closing answered 201 having written nothing — no Z-Bon, no
        // Kassenbuch entry, no payouts, no count, no transfer — and phase 2 went on to sign
        // entries that did not exist.

        // The daily Geldtransit's Ladenkasse leg is a fiscal entry like any other.
        // createTransferLegsInTransaction marks it PENDING and leaves the signing to
        // its caller — this closing — under the SAME client as the aggregate. Before
        // this it was never signed and never queued: PENDING forever, with no TSE
        // transaction, and TsePendingSweeper (bills only) never rescued it.
        val transferLegSigning =
            dailyTransferLegs?.let { legs ->
                cashBookTransferService.buildLegSigningData(
                    headerId = legs.fromHeaderId,
                    belegNr = legs.fromBelegNr,
                    netCashAmount = legs.amount.negate(),
                    entryType = KassenbuchEntryType.CASH_TRANSFER_OUT,
                    clientId = signingClientId ?: error("a Geldtransit leg was booked without a signer"),
                )
            }

        // F59: the top-up's Ladenkasse leg is the IN leg — signed like any fiscal transfer leg.
        val topUpLegSigning =
            topUpLegs?.let { legs ->
                cashBookTransferService.buildLegSigningData(
                    headerId = legs.toHeaderId,
                    belegNr = legs.toBelegNr,
                    netCashAmount = legs.amount,
                    entryType = KassenbuchEntryType.CASH_TRANSFER_IN,
                    clientId = signingClientId ?: error("the top-up leg was booked without a signer"),
                )
            }

        return ZBonCreationResult(
            responseDto = zbonResponseDto,
            zBonKassenbuchHeaderId = zBonKassenBuchEntry.id,
            signer = signer,
            transferLegSigning = transferLegSigning,
            topUpLegSigning = topUpLegSigning,
            tipSettlements = recordedSettlements,
            tipPayouts = bookedTipPayouts,
            cashCount = bookedCashCount,
            endedSessionCards = endedSessionCards,
        )
    }

    /**
     * Renders the Z-Bon PDF with no transaction open, then records its `documents` row and the link to the closing's
     * Kassenbuch entry in one transaction of their own, after the closing has committed. Best-effort: a failure is
     * logged and the closing stands; the PDF can be rendered again from the stored closing. The catch sits outside
     * every transaction, so a failed statement is never caught inside one: the record transaction rolls back whole
     * (no row without its link), and a rendered file whose record failed stays in the storage with no row.
     */
    private suspend fun storeZBonReportBestEffort(
        zBon: ZBonDto.ZBonResponseDto,
        employeeId: UUID,
        kassenbuchHeaderId: Long,
    ) {
        try {
            val rendered = documents.renderZBonReport(zBon)
            tx.run(write = true) { documents.recordZBonReport(rendered, employeeId, kassenbuchHeaderId) }
        } catch (e: Exception) {
            // A CancellationException is caught too: this runs under the closing's NonCancellable, so it can only be
            // an internal timeout of the step, and rethrowing it would skip phase 2's signatures (follow-up 24, M3).
            logger.warn(
                "ZBonServiceImpl.createReport: failed to generate Z-Bon PDF for Z-Bon {}, report still created",
                zBon.id,
                e,
            )
        }
    }

    /** Recalculates the favourite products after a committed closing. Best-effort, own transaction. */
    private suspend fun refreshFavouritesBestEffort(zBonId: Long) {
        try {
            favouriteProductService.updateFavourites()
            logger.info("ZBonServiceImpl.createReport: favourite products recalculated after Z-Bon {}", zBonId)
        } catch (e: Exception) {
            // Caught for the same reason as in storeZBonReportBestEffort: under NonCancellable only an internal
            // timeout can raise it, and phase 2 must still run.
            logger.warn(
                "ZBonServiceImpl.createReport: failed to recalculate favourite products after Z-Bon {}: {}",
                zBonId,
                e.message,
            )
        }
    }

    /**
     * The CREATE_REPORT audit row's `after_state`: the closing's response as JSON, plus which TSE client
     * signed its cash movements and why — the designated till, the calling till, the TSE-disabled
     * placeholder (nothing was signed) or none, because the closing had no movement that needed one.
     * The `CASH_SALE` aggregate is never signed, so a plain closing names no signer.
     */
    private fun closingAuditState(
        response: ZBonDto.ZBonResponseDto,
        signer: ClosingSigner.Signer?,
    ): String =
        buildJsonObject {
            put("signingClientId", signer?.clientId)
            put("signingClientSource", signer?.source?.name ?: ClosingSigner.NO_SIGNER_NEEDED)
            put("report", Json.encodeToJsonElement(ZBonDto.ZBonResponseDto.serializer(), response))
        }.toString()

    /**
     * The `PAY_OUT_EMPLOYEE_TIP` audit row of a payout booked in the closing (F58): the same operation,
     * entity (the Kassenbuch header + Beleg-Nr.) and TSE reference as the payout after a closing writes.
     * The block only reads — the booking committed with the closing.
     */

    /**
     * The audit row of a bank/payroll settlement recorded in a closing (F59) — the row a settlement
     * after the closing writes too (`SETTLE_EMPLOYEE_TIP_BANK_PAYROLL`), so the trail does not depend
     * on which dialog recorded it.
     */
    private suspend fun auditTipSettlement(
        settled: ClosingTipPayoutBooker.Settled,
        zBonId: Long,
        employeeId: String,
        deviceId: String,
    ) {
        auditor.audited(
            AuditSpec(
                context = "settleEmployeeTipViaBankPayroll(zBonId=$zBonId, employeeId=$employeeId, inClosing=true)",
                employeeId = employeeId,
                operation = "SETTLE_EMPLOYEE_TIP_BANK_PAYROLL",
                entityType = "EMPLOYEE_TIP_PAYOUT",
                deviceId = deviceId,
                auditEntity = { response ->
                    AuditEntityRef(id = response.payoutId.toString(), name = "Trinkgeld Bank/Lohn ${settled.recipientName}")
                },
                auditState = { Json.encodeToString(it) },
            ),
        ) {
            tx.run {
                val zBon = zBonRecords.findById(zBonId) ?: error("Z-Bon $zBonId vanished after its tip settlements were recorded")
                val status =
                    tipLedger.positionOf(zBon, settled.employeeId)?.toStatusDto()
                        ?: error("Employee ${settled.employeeId} lost their tip position in Z-Bon $zBonId")
                ZBonDto.TipPayoutResponseDto(
                    kassenbuchHeaderId = null,
                    belegNr = null,
                    status = status,
                    payoutId = settled.payoutId,
                    method = TipPayoutMethod.BANK_PAYROLL,
                )
            }
        }
    }

    private suspend fun auditTipPayout(
        payout: ClosingTipPayoutBooker.Booked,
        zBonId: Long,
        employeeId: String,
        deviceId: String,
    ) {
        auditor.audited(
            AuditSpec(
                context = "payOutEmployeeTip(zBonId=$zBonId, employeeId=$employeeId, inClosing=true)",
                employeeId = employeeId,
                operation = "PAY_OUT_EMPLOYEE_TIP",
                entityType = "KASSENBUCH",
                deviceId = deviceId,
                auditEntity = { (response, tseTransactionId) ->
                    AuditEntityRef(id = response.kassenbuchHeaderId.toString(), name = response.belegNr, fiscalRecordId = tseTransactionId)
                },
                auditState = { (response, _) -> Json.encodeToString(response) },
            ),
        ) {
            tx.run {
                val zBon = zBonRecords.findById(zBonId) ?: error("Z-Bon $zBonId vanished after its tip payouts were booked")
                val status =
                    tipLedger.positionOf(zBon, payout.employeeId)?.toStatusDto()
                        ?: error("Employee ${payout.employeeId} lost their tip position in Z-Bon $zBonId")
                val tseTransactionId = kassenbuchRecords.findHeader(payout.headerId)?.tseTransactionId?.toString()
                ZBonDto.TipPayoutResponseDto(
                    kassenbuchHeaderId = payout.headerId,
                    belegNr = payout.belegNr,
                    status = status,
                ) to tseTransactionId
            }
        }
    }

    override suspend fun getZBonHistory(
        startDate: String,
        endDate: String,
    ): List<ZBonDto.ZBonSummeryDto> {
        try {
            LocalDate.parse(startDate)
            LocalDate.parse(endDate)
        } catch (e: Exception) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.BadRequest,
                "Invalid date format. Expected YYYY-MM-DD.",
            )
        }
        val currency = configManager.getDefaultCurrency()
        // A closing spans from the previous close until its own, so its start usually precedes the requested window:
        // requiring full containment would hide the Kassenabschluss from the period it was actually closed in.
        val start = LocalDate.parse(startDate).atTime(0, 0, 0)
        val end = LocalDate.parse(endDate).atTime(23, 59, 59)
        return tx.run { zBonRecords.overlappingDays(start, end) }.map { it.toSummaryDto(currency) }
    }

    override suspend fun getRecentReports(limit: Int): List<ZBonDto.ZBonSummeryDto> {
        val currency = configManager.getDefaultCurrency()
        return tx.run { zBonRecords.recent(limit) }.map { it.toSummaryDto(currency) }
    }

    /** A closing as the history and the dashboard list it. */
    private fun ZBonRecord.toSummaryDto(currency: String): ZBonDto.ZBonSummeryDto =
        ZBonDto.ZBonSummeryDto(
            id = id,
            zbonNummer = zbonNummer,
            startTime = startTime.toString(),
            endTime = endTime.toString(),
            totalRevenue = totalPosRevenue.toDecimalString(),
            currency = currency,
        )

    override suspend fun getZBonPdfBytes(zbonId: Long): ByteArray {
        // Try the stored PDF via the Kassenbuch header that actually carries it.
        //
        // `kasseBuch` is NOT "the Z-Bon's entry": createReport attributes EVERY unswept fiscal
        // header of the period to the report (`sweepIntoZBon` sets every `zbon_id` still NULL), so
        // this collection is the whole day's Kassenbuch — cash expenses, deposits, corrections and
        // both Geldtransit legs — and each of those carries its OWN linked Beleg. Only the
        // aggregate CASH_SALE entry gets the Z-Bon report attached, by
        // `KassenbuchDocumentsImpl.recordZBonReport`.
        //
        // Taking `.firstOrNull()` therefore returned an arbitrary row's document — in practice the
        // day's earliest entry, so an expense receipt or the Geldtransit Eigenbeleg — and the
        // download handed the operator a different document that is also a valid PDF, which is
        // exactly the kind of wrong answer nobody notices. Select by document type instead.
        // The transaction only resolves the stored document's id; the file is read after it.
        val storedPdfId =
            tx.run {
                if (zBonRecords.findById(zbonId) == null) return@run null
                documents.storedZBonReportId(linkedDocumentIdsOfZBon(zbonId))
            }

        if (storedPdfId != null) {
            // Treat any failure as "fall through to regen" — best-effort retrieval.
            try {
                val bytes = documents.documentBytes(storedPdfId)
                logger.info(
                    "ZBonServiceImpl.getZBonPdfBytes: returning stored PDF for Z-Bon {} (documentId={})",
                    zbonId,
                    storedPdfId,
                )
                return bytes
            } catch (e: Exception) {
                logger.warn(
                    "ZBonServiceImpl.getZBonPdfBytes: stored PDF not found on disk for Z-Bon {}, falling back to regeneration",
                    zbonId,
                )
            }
        }

        logger.info("ZBonServiceImpl.getZBonPdfBytes: regenerating PDF for Z-Bon {}", zbonId)
        val report = getReportById(zbonId, true)
        return documents.zBonReportPdf(report)
    }

    /** The linked documents of the entries closing [zBonId] swept or booked, in entry id order. */
    private fun linkedDocumentIdsOfZBon(zBonId: Long): List<Long> = views.headersOf(zBonId).mapNotNull { it.linkedDocumentId }

    // -------- Local PosException helpers --------

    private fun zBonNotFound(id: Long) =
        PosException(
            PosErrorCode.ZBON_NOT_FOUND,
            HttpStatusCode.NotFound,
            "ZBon with id=$id not found",
        )

    /**
     * An open table blocks the daily close: a typed 409 the till explains ("Tische noch offen"),
     * not a 400 VALIDATION_FAILED it rendered as "Unerwarteter Fehler" (E2E-2026-09-18 #19).
     */
    private fun tablesOpen(tableNumber: String) =
        PosException(
            PosErrorCode.ZBON_TABLES_OPEN,
            HttpStatusCode.Conflict,
            "Table $tableNumber is occupied by open items - cannot create Z-report",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
