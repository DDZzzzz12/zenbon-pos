/**
 * Implementation of [CashBookTransferService].
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Follows the same two-phase create + TSE-sign shape as
 * [KassenbuchServiceImpl.createSignedEntry], delegating the fiscal leg to the shared
 * [KassenbuchTseSigner] rather than duplicating the TSE-calling logic.
 *
 * Phase 1 renders both legs' Eigenbelege before its locked transaction and books them in it ([PrerenderedEigenbelege],
 * fiscal slice 4, lead ruling 1): both legs, their two document rows and links, or nothing. From the commit to the
 * recorded TSE outcome the call runs under [NonCancellable] (ruling 4).
 */
package org.example.project.features.kassenbuch.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.core.utils.truncateAtWordBoundary
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.export.dsfinvk.builder.KassenbuchDsfinvkMapping
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.domain.KassenbuchEntryDrafts
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.terminal.domain.resolveSigningClientId
import org.example.project.features.tse.domain.service.TseTransactionService
import org.example.project.features.zBon.domain.DrawerCashDerivation
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.builder.tse.KassenbuchProcessDataBuilder
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.formatGerman
import org.example.project.utils.log.AuditEntityRef
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.util.UUID

class CashBookTransferServiceImpl(
    private val books: CashBookRecordRepository,
    private val records: KassenbuchRecordRepository,
    /** The one Kassenbuch row writer and Beleg-Nr source. */
    private val writer: KassenbuchEntryWriter,
    private val links: KassenbuchDocumentLinks,
    private val employees: EmployeeRepository,
    private val terminalRepository: TerminalRepository,
    private val documents: KassenbuchDocuments,
    private val tseSigner: KassenbuchTseSigner,
    private val configManager: IShopConfigurationManager,
    private val auditor: OperationAuditor,
    private val tx: Transactor,
    private val engine: DatabaseEngine,
    /** The fiscal drawer's not-yet-closed cash takings, for the Kassenminus guard. */
    private val drawer: DrawerCashDerivation,
) : CashBookTransferService {
    private val logger = LoggerFactory.getLogger(CashBookTransferServiceImpl::class.java)

    private val prerendered = PrerenderedEigenbelege(documents, tx, engine)

    /** What Phase 1 hands to Phase 2 for the fiscal leg's TSE signing — null when neither leg is fiscal. */
    internal data class LegSigningData(
        val headerId: Long,
        val belegNr: String,
        val processData: String,
        val processType: String,
        val clientId: String,
    )

    internal data class TransferLegs(
        val fromHeaderId: Long,
        val toHeaderId: Long,
        val fromBelegNr: String,
        val toBelegNr: String,
        val amount: BigDecimal,
        val signing: LegSigningData?,
    )

    /**
     * Both legs of a Geldtransit as the guards and the Beleg-Nr series give them, before anything is written: the
     * books, the amount moved, and each leg's number. [outContent] and [inContent] are the legs' Eigenbelege.
     */
    internal data class PlannedLegs(
        val fromBook: CashBookRecord,
        val toBook: CashBookRecord,
        val amount: BigDecimal,
        val belegDatum: String,
        val employeeId: UUID,
        val note: String?,
        val outBelegNr: String,
        val inBelegNr: String,
    ) {
        val outContent: EigenbelegContent
            get() =
                EigenbelegContent(
                    belegNr = outBelegNr,
                    date = belegDatum,
                    entryType = KassenbuchEntryType.CASH_TRANSFER_OUT.displayName,
                    amount = "-${formatGerman(amount)} EUR",
                    description = transferDescription("an", toBook.name, inBelegNr, note),
                    employeeId = employeeId,
                )

        val inContent: EigenbelegContent
            get() =
                EigenbelegContent(
                    belegNr = inBelegNr,
                    date = belegDatum,
                    entryType = KassenbuchEntryType.CASH_TRANSFER_IN.displayName,
                    amount = "+${formatGerman(amount)} EUR",
                    description = transferDescription("von", fromBook.name, outBelegNr, note),
                    employeeId = employeeId,
                )

        private fun transferDescription(
            preposition: String,
            counterpartyName: String,
            counterpartyBelegNr: String,
            note: String?,
        ): String =
            buildString {
                append("Geldtransit $preposition $counterpartyName (Beleg $counterpartyBelegNr)")
                if (!note.isNullOrBlank()) append(". $note")
            }
    }

    /**
     * The Storno pair of transfer [originalOut]/[originalIn] before anything is written: the books (the originals'),
     * the amount that moved, each reversal leg's number, and their Storno-Eigenbelege.
     */
    private data class PlannedReversal(
        val originalOut: KassenbuchHeaderRecord,
        val originalIn: KassenbuchHeaderRecord,
        val fromBook: CashBookRecord,
        val toBook: CashBookRecord,
        val amount: BigDecimal,
        val employeeId: UUID,
        val reason: String,
        val outReversalBelegNr: String,
        val inReversalBelegNr: String,
    ) {
        /** The OUT leg's Storno: cash comes back into [fromBook]. */
        val outContent: EigenbelegContent
            get() =
                EigenbelegContent(
                    belegNr = outReversalBelegNr,
                    date = originalOut.belegDatum,
                    entryType = KassenbuchEntryType.CASH_TRANSFER_IN.displayName,
                    amount = "+${formatGerman(amount)} EUR",
                    description = "Storno zu Beleg-Nr. ${originalOut.belegNr}",
                    employeeId = employeeId,
                    correctsBelegNr = originalOut.belegNr,
                    correctsDate = originalOut.belegDatum,
                    reason = reason,
                )

        /** The IN leg's Storno: cash goes back out of [toBook]. */
        val inContent: EigenbelegContent
            get() =
                EigenbelegContent(
                    belegNr = inReversalBelegNr,
                    date = originalIn.belegDatum,
                    entryType = KassenbuchEntryType.CASH_TRANSFER_OUT.displayName,
                    amount = "-${formatGerman(amount)} EUR",
                    description = "Storno zu Beleg-Nr. ${originalIn.belegNr}",
                    employeeId = employeeId,
                    correctsBelegNr = originalIn.belegNr,
                    correctsDate = originalIn.belegDatum,
                    reason = reason,
                )
    }

    /**
     * Audited as `CREATE_CASH_TRANSFER` (admin20 NOTE-C: a Geldtransit moved cash between books and
     * left no `transaction_audit_log` row, unlike every other Kassenbuch booking). The row names the
     * transfer id — the key both legs share — and their two Belegnummern.
     */
    override suspend fun createTransfer(
        employeeId: String,
        deviceId: String?,
        request: CashBookDto.CreateTransferRequestDto,
    ): CashBookDto.TransferResponseDto =
        auditor.audited(
            AuditSpec(
                context = "createTransfer(from=${request.fromBookId}, to=${request.toBookId}, employeeId=$employeeId)",
                employeeId = employeeId,
                operation = "CREATE_CASH_TRANSFER",
                entityType = "KASSENBUCH",
                deviceId = deviceId,
                auditEntity = ::namesTheTransfer,
                auditState = ::transferStateJson,
            ),
        ) { bookTransfer(employeeId, deviceId, request) }

    /**
     * Audited as `REVERSE_CASH_TRANSFER`. A refusal names the transfer it tried to reverse, so it
     * shows up in that transfer's audit trail; a success names the fresh reversal pair.
     */
    override suspend fun reverseTransfer(
        employeeId: String,
        deviceId: String?,
        transferId: String,
        reason: String,
    ): CashBookDto.TransferResponseDto =
        auditor.audited(
            AuditSpec(
                context = "reverseTransfer(transferId=$transferId, employeeId=$employeeId)",
                employeeId = employeeId,
                operation = "REVERSE_CASH_TRANSFER",
                entityType = "KASSENBUCH",
                deviceId = deviceId,
                auditEntity = ::namesTheTransfer,
                failedEntityId = transferId.takeIf { it.isNotBlank() && it.length <= 50 },
                auditState = ::transferStateJson,
            ),
        ) { bookReversal(employeeId, deviceId, transferId, reason) }

    /** The audit row's `after_state` as JSON, not the DTO's Kotlin `toString()` (emu21 NOTE-u). */
    private fun transferStateJson(response: CashBookDto.TransferResponseDto): String = Json.encodeToString(response)

    /** The audit row's entity: the pair's shared transfer id, named by both Belegnummern. */
    private fun namesTheTransfer(response: CashBookDto.TransferResponseDto): AuditEntityRef =
        AuditEntityRef(id = response.transferId, name = "${response.fromBelegNr} / ${response.toBelegNr}")

    private suspend fun bookTransfer(
        employeeId: String,
        deviceId: String?,
        request: CashBookDto.CreateTransferRequestDto,
    ): CashBookDto.TransferResponseDto {
        request.validate().firstOrNull()?.let {
            throw validationFailed(it)
        }
        // CLAUDE.md rule 8: the DTO validates shape, but a fiscal path re-checks server-side.
        val amount =
            request.amount.toBigDecimalOrNull()?.takeIf { it > BigDecimal.ZERO }
                ?: throw validationFailed("amount must be a positive decimal string")

        val transferId = UUID.randomUUID().toString()
        val employeeUuid = UUID.fromString(employeeId)

        // Read the TSE mode BEFORE any transaction, for the same reason the ERP config is read early in
        // KassenbuchServiceImpl.createSignedEntry: on a cache miss `getTseMode()` takes `configMutex` and falls
        // through to its own transaction, and a `tx.run` block cannot suspend. Acquiring a mutex while holding a DB
        // connection is also a lock-ordering hazard — and the locked transaction holds `FiscalLocks.CASH_LEDGER`, so
        // stalling inside it would block every Z-Bon and Kassenbuch write shop-wide. Read once, every attempt of
        // phase 1 sees one consistent mode.
        val tseMode = configManager.getTseMode()

        // Phase 1: both legs or neither — the legs, their two Eigenbelege and links in ONE locked transaction, the
        // PDFs rendered before it.
        //
        // Round-8 R7-D9, the SAME lock and the SAME reason as KassenbuchServiceImpl.createSignedEntry: the locked
        // transaction serialises Kassenbuch creation against ZBonServiceImpl.createReport, which holds
        // FiscalLocks.CASH_LEDGER for its whole closing transaction. Without it a transfer leg can commit invisibly
        // INSIDE the closing's REPEATABLE_READ snapshot and be stranded is_locked=false — and there is no
        // unlock/delete/repair path for a stranded entry. It also serialises the Kassenminus guard: two concurrent
        // transfers out of the same book would otherwise both read the pre-transfer balance, both pass
        // KassenminusGuard.requireCovered, and together overdraw it. The guards and numbers that bind are the ones
        // re-run under the lock.
        val legs =
            prerendered.book(
                plan = { planTransfer(request, amount, employeeId, employeeUuid) },
                contentsOf = { listOf(it.outContent, it.inContent) },
                bookNamesOf = { listOf(it.fromBook.name, it.toBook.name) },
                write = { plan, documentIds -> writeTransfer(plan, documentIds, transferId, deviceId, tseMode) },
            )

        // Phase 2: sign the fiscal leg only, not retried — the entry is already committed. Under NonCancellable
        // from the commit to the recorded outcome (ruling 4). A signing failure strands that leg PENDING for
        // TsePendingSweeper, same as any ordinary entry.
        return withContext(NonCancellable) {
            signFiscalLeg(legs.signing)
            CashBookDto.TransferResponseDto(
                transferId = transferId,
                fromLegHeaderId = legs.fromHeaderId,
                toLegHeaderId = legs.toHeaderId,
                fromBelegNr = legs.fromBelegNr,
                toBelegNr = legs.toBelegNr,
                amount = amount.toPlainString(),
            )
        }
    }

    /** The guards of an operator transfer, in their order, and its two legs; caller's transaction, writes nothing. */
    private fun planTransfer(
        request: CashBookDto.CreateTransferRequestDto,
        amount: BigDecimal,
        employeeId: String,
        employeeUuid: UUID,
    ): PlannedLegs {
        val from = books.findById(request.fromBookId) ?: throw bookNotFound(request.fromBookId)
        val to = books.findById(request.toBookId) ?: throw bookNotFound(request.toBookId)
        // Checked here too (not just inside planLegs below) to keep this exact error priority: these run before the
        // employee lookup. Cheap and side-effect-free, so re-running them there is harmless.
        requireCompatibleBooks(from, to)
        KassenminusGuard.requireCovered(records, from, amount, KassenminusGuard.Takings.UNBOOKED_IN_DRAWER, drawer::unbookedCashTakings)

        employees.getEmployeeById(employeeUuid)
            ?: throw PosException(
                PosErrorCode.EMPLOYEE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "Employee not found: $employeeId",
            )

        return planLegs(from, to, amount, request.belegDatum, employeeUuid, request.note, KassenminusGuard.Takings.UNBOOKED_IN_DRAWER)
    }

    /** Phase 1's writes of an operator transfer, under the lock: both legs, linked to [documentIds], and the signing data. */
    private fun writeTransfer(
        plan: PlannedLegs,
        documentIds: List<Long>,
        transferId: String,
        deviceId: String?,
        tseMode: TseMode,
    ): TransferLegs {
        val (outDocumentId, inDocumentId) = documentIds
        val built = writeLegs(plan, transferId, outDocumentId, inDocumentId, belegtextForToLeg = null)

        // Signing stays here rather than in writeLegs: it needs THIS request's deviceId, which the shared leg
        // writer does not take — the Z-Bon caller (ZBonServiceImpl.createReport) signs the fiscal leg through its
        // own terminal context instead, so deviceId-based signing is createTransfer-specific. A refusal here rolls
        // both legs back, after the render, as before.
        val signing =
            when {
                plan.fromBook.isFiscal ->
                    buildSigningData(
                        built.fromHeaderId,
                        built.fromBelegNr,
                        plan.amount.negate(),
                        KassenbuchEntryType.CASH_TRANSFER_OUT,
                        deviceId,
                        tseMode,
                    )
                plan.toBook.isFiscal ->
                    buildSigningData(
                        built.toHeaderId,
                        built.toBelegNr,
                        plan.amount,
                        KassenbuchEntryType.CASH_TRANSFER_IN,
                        deviceId,
                        tseMode,
                    )
                else -> null
            }

        logger.info(
            "CashBookTransferServiceImpl.createTransfer: transferId={} from={}({}) to={}({}) amount={}",
            transferId,
            plan.fromBook.id,
            built.fromBelegNr,
            plan.toBook.id,
            built.toBelegNr,
            plan.amount,
        )

        return built.copy(signing = signing)
    }

    /**
     * Builds both legs of a transfer **inside the caller's transaction**, taking their Eigenbelege from [eigenbelege].
     *
     * For `ZBonServiceImpl.createReport`, which books the daily Geldtransit and the tip top-up from inside its own
     * transaction. The closing rendered both legs' Eigenbelege before that transaction, from its forecast of what it
     * books (lead ruling 6, (A″)), so this is non-suspend and renders nothing: [eigenbelege] records each leg's
     * document row here, in booking order. [createTransfer] renders before its own locked transaction instead
     * ([PrerenderedEigenbelege]) and calls the same [writeLegs]; the Z-Bon path signs the fiscal leg through the
     * closing's own terminal context.
     *
     * Requires an ambient transaction and `FiscalLocks.CASH_LEDGER` to already be held. Both legs' numbers are of
     * [at]'s month, the closing's one booking instant.
     *
     * [belegtextForToLeg] overrides the `toBook` leg's default `"Geldtransit von ${fromBook.name}"`
     * text — the Z-Bon path's daily takings transfer reads "Tageseinnahmen" instead, since it isn't
     * an operator-initiated Geldtransit. Null (the default) keeps the operator transfer's text.
     *
     * [takings] decides what the source book may pay out (the Kassenminus guard): an operator
     * transfer counts the fiscal drawer's not-yet-closed takings ([KassenminusGuard.Takings.UNBOOKED_IN_DRAWER]);
     * a closing has booked them already ([KassenminusGuard.Takings.BOOKED_BY_CLOSING]). Required,
     * not defaulted, so no caller picks the wrong one by omission.
     */
    internal fun createTransferLegsInTransaction(
        fromBook: CashBookRecord,
        toBook: CashBookRecord,
        amount: BigDecimal,
        belegDatum: String,
        employeeId: UUID,
        transferId: String,
        note: String?,
        belegtextForToLeg: String? = null,
        takings: KassenminusGuard.Takings,
        at: LocalDateTime,
        eigenbelege: InClosingEigenbelege,
    ): TransferLegs {
        val plan = planLegs(fromBook, toBook, amount, belegDatum, employeeId, note, takings) { writer.nextBelegNr(it, at) }
        // One Eigenbeleg PER LEG: linkedDocumentId is uniqueIndex, so the two legs cannot share one document.
        val outDocumentId = eigenbelege.documentFor(plan.outContent)
        val inDocumentId = eigenbelege.documentFor(plan.inContent)
        return writeLegs(plan, transferId, outDocumentId, inDocumentId, belegtextForToLeg)
    }

    /** The binding guards of a transfer's legs and their two numbers; caller's transaction, writes nothing. */
    private fun planLegs(
        fromBook: CashBookRecord,
        toBook: CashBookRecord,
        amount: BigDecimal,
        belegDatum: String,
        employeeId: UUID,
        note: String?,
        takings: KassenminusGuard.Takings,
        nextBelegNr: (Long) -> String = writer::nextBelegNr,
    ): PlannedLegs {
        requireCompatibleBooks(fromBook, toBook)
        KassenminusGuard.requireCovered(records, fromBook, amount, takings, drawer::unbookedCashTakings)
        return PlannedLegs(
            fromBook = fromBook,
            toBook = toBook,
            amount = amount,
            belegDatum = belegDatum,
            employeeId = employeeId,
            note = note,
            outBelegNr = nextBelegNr(fromBook.id),
            inBelegNr = nextBelegNr(toBook.id),
        )
    }

    /**
     * Writes both legs of [plan] in the caller's transaction, linked to their documents. Non-suspend: the operator
     * transfer's locked `tx.run` and the Z-Bon's closing transaction both call it.
     *
     * A non-fiscal book (Tresor, Nebenkasse) is not an elektronisches Aufzeichnungssystem — §146a does not reach it.
     * At most ONE of the two books is the shop's fiscal Ladenkasse, so at most one leg is PENDING; the caller decides
     * whether and how to sign it.
     */
    private fun writeLegs(
        plan: PlannedLegs,
        transferId: String,
        outDocumentId: Long,
        inDocumentId: Long,
        belegtextForToLeg: String?,
    ): TransferLegs {
        val outHeader =
            createLeg(
                book = plan.fromBook,
                counterparty = plan.toBook,
                entryType = KassenbuchEntryType.CASH_TRANSFER_OUT,
                signedAmount = plan.amount.negate(),
                belegNr = plan.outBelegNr,
                belegDatum = plan.belegDatum,
                belegtext = "Geldtransit an ${plan.toBook.name}",
                nachricht = plan.note,
                transferId = transferId,
                employeeId = plan.employeeId,
                documentId = outDocumentId,
            )
        val inHeader =
            createLeg(
                book = plan.toBook,
                counterparty = plan.fromBook,
                entryType = KassenbuchEntryType.CASH_TRANSFER_IN,
                signedAmount = plan.amount,
                belegNr = plan.inBelegNr,
                belegDatum = plan.belegDatum,
                belegtext = belegtextForToLeg ?: "Geldtransit von ${plan.fromBook.name}",
                nachricht = plan.note,
                transferId = transferId,
                employeeId = plan.employeeId,
                documentId = inDocumentId,
            )

        return TransferLegs(
            fromHeaderId = outHeader.id,
            toHeaderId = inHeader.id,
            fromBelegNr = plan.outBelegNr,
            toBelegNr = plan.inBelegNr,
            amount = plan.amount,
            signing = null,
        )
    }

    /**
     * Reverses a whole transfer (both legs) as a Storno pair. See the interface doc for why a
     * transfer is never corrected leg-by-leg — [KassenbuchServiceImpl.createCorrection] refuses
     * any header with a non-null `transferId` and points the caller here.
     *
     * Mirrors [createTransfer]'s two-phase shape and reuses [createLeg]/[buildSigningData]: the
     * only differences are that the amounts/entry types are the mirror image of the originals,
     * each new leg carries `correctionRole = REVERSAL` + `correctsHeaderId`, and the pair shares a
     * FRESH `transferId` rather than the original's.
     */
    private suspend fun bookReversal(
        employeeId: String,
        deviceId: String?,
        transferId: String,
        reason: String,
    ): CashBookDto.TransferResponseDto {
        if (reason.isBlank()) {
            throw validationFailed("A reason is required to reverse a transfer")
        }

        val employeeUuid = UUID.fromString(employeeId)
        val reversalTransferId = UUID.randomUUID().toString()

        // Hoisted above every transaction for the same reason as in createTransfer — see there. The locked
        // transaction holds the same shared lock.
        val tseMode = configManager.getTseMode()

        // Phase 1: both reversal legs or neither, in ONE locked transaction, their Storno-Eigenbelege rendered
        // before it — same atomicity contract and lock as createTransfer.
        val legs =
            prerendered.book(
                plan = { planReversal(transferId, employeeId, employeeUuid, reason) },
                contentsOf = { listOf(it.outContent, it.inContent) },
                bookNamesOf = { listOf(it.fromBook.name, it.toBook.name) },
                write = { plan, documentIds -> writeReversal(plan, documentIds, transferId, reversalTransferId, deviceId, tseMode) },
            )

        // Phase 2: sign the fiscal leg only, not retried — same contract as createTransfer.
        return withContext(NonCancellable) {
            signFiscalLeg(legs.signing)
            CashBookDto.TransferResponseDto(
                transferId = reversalTransferId,
                fromLegHeaderId = legs.fromHeaderId,
                toLegHeaderId = legs.toHeaderId,
                fromBelegNr = legs.fromBelegNr,
                toBelegNr = legs.toBelegNr,
                amount = legs.amount.toPlainString(),
            )
        }
    }

    /** The guards of a transfer reversal, in their order, and its Storno pair; caller's transaction, writes nothing. */
    private fun planReversal(
        transferId: String,
        employeeId: String,
        employeeUuid: UUID,
        reason: String,
    ): PlannedReversal {
        val originalLegs = records.findByTransferId(transferId)
        val originalOut = originalLegs.firstOrNull { it.entryType == KassenbuchEntryType.CASH_TRANSFER_OUT }
        val originalIn = originalLegs.firstOrNull { it.entryType == KassenbuchEntryType.CASH_TRANSFER_IN }
        if (originalOut == null || originalIn == null) {
            throw transferNotFound(transferId)
        }

        // A locked leg (already swept into a closed Z-Bon) MUST still be reversible — locking
        // freezes document attachment, not correction. No isLocked check here, deliberately.

        // Double-storno guard: hasReversal finds a REVERSAL whose correctsHeaderId ==
        // headerId, which is exactly the shape writeReversal creates — so a second call
        // for the same transferId is caught by the very rows the first call wrote.
        if (records.hasReversal(originalOut.id) || records.hasReversal(originalIn.id)) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.UnprocessableEntity,
                "Transfer $transferId has already been reversed",
            )
        }

        val fromBook = checkNotNull(books.findById(originalOut.cashBookId)) { "Cash book ${originalOut.cashBookId} not found" }
        val toBook = checkNotNull(books.findById(originalIn.cashBookId)) { "Cash book ${originalIn.cashBookId} not found" }

        employees.getEmployeeById(employeeUuid)
            ?: throw PosException(
                PosErrorCode.EMPLOYEE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "Employee not found: $employeeId",
            )

        return PlannedReversal(
            originalOut = originalOut,
            originalIn = originalIn,
            fromBook = fromBook,
            toBook = toBook,
            // The magnitude that physically moved — the IN leg's stored amount is already
            // positive, so it needs no sign massaging.
            amount = originalIn.totalAmount,
            employeeId = employeeUuid,
            reason = reason,
            outReversalBelegNr = writer.nextBelegNr(fromBook.id),
            inReversalBelegNr = writer.nextBelegNr(toBook.id),
        )
    }

    /** Phase 1's writes of a reversal, under the lock: the Storno pair linked to [documentIds], and the signing data. */
    private fun writeReversal(
        plan: PlannedReversal,
        documentIds: List<Long>,
        transferId: String,
        reversalTransferId: String,
        deviceId: String?,
        tseMode: TseMode,
    ): TransferLegs {
        // Each reversal leg has its OWN Storno-Eigenbeleg: linkedDocumentId is uniqueIndex, so the two legs cannot
        // share one document, same as the original pair.
        val (outReversalDoc, inReversalDoc) = documentIds
        val fromBook = plan.fromBook
        val toBook = plan.toBook

        // Reversal of the OUT leg: same book (fromBook), opposite entry type/sign, cash comes BACK in.
        val reversalOfOut =
            createLeg(
                book = fromBook,
                counterparty = toBook,
                entryType = KassenbuchEntryType.CASH_TRANSFER_IN,
                signedAmount = plan.amount,
                belegNr = plan.outReversalBelegNr,
                belegDatum = plan.originalOut.belegDatum,
                belegtext = "Storno Geldtransit von ${toBook.name}",
                nachricht = plan.reason,
                transferId = reversalTransferId,
                employeeId = plan.employeeId,
                documentId = outReversalDoc,
                correctsHeaderId = plan.originalOut.id,
                correctionRole = CorrectionRole.REVERSAL,
            )
        // Reversal of the IN leg: same book (toBook), opposite entry type/sign, cash goes back OUT.
        val reversalOfIn =
            createLeg(
                book = toBook,
                counterparty = fromBook,
                entryType = KassenbuchEntryType.CASH_TRANSFER_OUT,
                signedAmount = plan.amount.negate(),
                belegNr = plan.inReversalBelegNr,
                belegDatum = plan.originalIn.belegDatum,
                belegtext = "Storno Geldtransit an ${fromBook.name}",
                nachricht = plan.reason,
                transferId = reversalTransferId,
                employeeId = plan.employeeId,
                documentId = inReversalDoc,
                correctsHeaderId = plan.originalIn.id,
                correctionRole = CorrectionRole.REVERSAL,
            )

        // Same fiscal/non-fiscal split as the original pair — the fiscal book didn't change.
        val signing =
            when {
                fromBook.isFiscal ->
                    buildSigningData(
                        reversalOfOut.id,
                        plan.outReversalBelegNr,
                        plan.amount,
                        KassenbuchEntryType.CASH_TRANSFER_IN,
                        deviceId,
                        tseMode,
                    )
                toBook.isFiscal ->
                    buildSigningData(
                        reversalOfIn.id,
                        plan.inReversalBelegNr,
                        plan.amount.negate(),
                        KassenbuchEntryType.CASH_TRANSFER_OUT,
                        deviceId,
                        tseMode,
                    )
                else -> null
            }

        logger.info(
            "CashBookTransferServiceImpl.reverseTransfer: originalTransferId={} reversalTransferId={} from={}({}) to={}({}) amount={}",
            transferId,
            reversalTransferId,
            fromBook.id,
            plan.outReversalBelegNr,
            toBook.id,
            plan.inReversalBelegNr,
            plan.amount,
        )

        return TransferLegs(
            fromHeaderId = reversalOfOut.id,
            toHeaderId = reversalOfIn.id,
            fromBelegNr = plan.outReversalBelegNr,
            toBelegNr = plan.inReversalBelegNr,
            amount = plan.amount,
            signing = signing,
        )
    }

    /** Phase 2: signs the committed fiscal leg, if any; the caller runs it under `NonCancellable`. */
    private suspend fun signFiscalLeg(signing: LegSigningData?) {
        signing?.let {
            tseSigner.sign(
                headerId = it.headerId,
                belegNr = it.belegNr,
                processData = it.processData,
                processType = it.processType,
                clientId = it.clientId,
            )
        }
    }

    private fun requireCompatibleBooks(
        from: CashBookRecord,
        to: CashBookRecord,
    ) {
        if (from.shopId != to.shopId) {
            throw validationFailed("Cash books belong to different shops")
        }
        if (!from.isActive || !to.isActive) {
            throw validationFailed("Both cash books must be active")
        }
    }

    /**
     * Creates one leg's header + single line item, its signing status in the insert, and links its document; no VAT
     * (a Geldtransit is not a Geschäftsvorfall). [correctsHeaderId]/[correctionRole] are non-null only when this leg
     * is a reversal — [reverseTransfer] reuses this same helper for its Storno pair rather than duplicating the
     * header/line-item shape.
     */
    private fun createLeg(
        book: CashBookRecord,
        counterparty: CashBookRecord,
        entryType: KassenbuchEntryType,
        signedAmount: BigDecimal,
        belegNr: String,
        belegDatum: String,
        belegtext: String,
        nachricht: String?,
        transferId: String,
        employeeId: UUID,
        documentId: Long,
        correctsHeaderId: Long? = null,
        correctionRole: CorrectionRole? = null,
    ): KassenbuchHeaderRecord {
        val header =
            writer.create(
                KassenbuchEntryDrafts.of(
                    shopId = book.shopId,
                    employeeId = employeeId,
                    header =
                        KassenbuchDto.KassenbuchData(
                            entryType = entryType,
                            belegNr = belegNr,
                            vorzBetrag = signedAmount.toPlainString(),
                            belegDatum = belegDatum,
                            belegtext = belegtext.take(60),
                            nachricht = nachricht?.truncateAtWordBoundary(120),
                            cashBookId = book.id,
                            counterpartyBookId = counterparty.id,
                            transferId = transferId,
                            correctsHeaderId = correctsHeaderId,
                            correctionRole = correctionRole,
                        ),
                    lines = listOf(KassenbuchDto.LineItemData(vorzBetrag = signedAmount.toPlainString(), ustSatz = null)),
                    status = if (book.isFiscal) TseSigningStatus.PENDING else TseSigningStatus.NOT_APPLICABLE,
                ),
            )
        links.link(header.id, documentId)
        return header
    }

    /**
     * Builds the Kassenbeleg-V1 TSE payload for the fiscal leg, mirroring
     * [KassenbuchServiceImpl.createSignedEntry]'s Kassenbeleg branch: a Geldtransit's BON_TYP is
     * always „Beleg" (only CLOSING_BALANCE maps to AVSonstige), so it signs as a cash receipt.
     *
     * Takes the header's id rather than the record: the leg writer hands back only the ids on [TransferLegs].
     */
    private fun buildSigningData(
        headerId: Long,
        belegNr: String,
        netCashAmount: BigDecimal,
        entryType: KassenbuchEntryType,
        deviceId: String?,
        mode: TseMode,
    ): LegSigningData {
        val dev =
            deviceId ?: throw validationFailed("deviceId is required to sign the fiscal leg of a transfer")
        // Stage 4b: the fiscal leg signs under the CALLING station's own TSE client, so it must pass
        // the same guard as an order or a bill. `requireSigningTerminal` now asserts that itself,
        // which is why the mode has to be threaded down here — see TerminalSigningGuard.
        val clientId = resolveSigningClientId(terminalRepository, dev, mode)
        return buildLegSigningData(headerId, belegNr, netCashAmount, entryType, clientId)
    }

    /**
     * The Kassenbeleg-V1 payload for a fiscal transfer leg under an ALREADY-resolved TSE client.
     *
     * Split from [buildSigningData] for `ZBonServiceImpl.createReport`, which signs its daily
     * Geldtransit's Ladenkasse leg under the closing's own client — resolved once, for the
     * aggregate — rather than re-running the terminal guard. One payload definition for the
     * manual and the automatic Geldtransit, so the two cannot drift.
     */
    internal fun buildLegSigningData(
        headerId: Long,
        belegNr: String,
        netCashAmount: BigDecimal,
        entryType: KassenbuchEntryType,
        clientId: String,
    ): LegSigningData {
        val vorgangstyp = KassenbuchDsfinvkMapping.getBonTyp(entryType)
        val lineItems = listOf(KassenbuchDto.LineItemData(vorzBetrag = netCashAmount.toPlainString(), ustSatz = null))
        val processData =
            KassenbuchProcessDataBuilder.buildKassenbelegV1(
                vorgangstyp = vorgangstyp,
                entryType = entryType,
                correctedEntryType = null,
                lineItems = lineItems,
                netCashAmount = netCashAmount,
                totalNonCashWithdrawals = null,
            )

        return LegSigningData(
            headerId = headerId,
            belegNr = belegNr,
            processData = processData,
            processType = TseTransactionService.PROCESS_TYPE_RECEIPT,
            clientId = clientId,
        )
    }

    private fun bookNotFound(id: Long) = PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, "Cash book with id=$id not found")

    private fun transferNotFound(transferId: String) =
        PosException(
            PosErrorCode.RESOURCE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Transfer with id=$transferId not found (both legs required)",
        )

    private fun validationFailed(msg: String) = PosException(PosErrorCode.VALIDATION_FAILED, HttpStatusCode.BadRequest, msg)
}
