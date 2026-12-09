/**
 * Implementation of [CashBookService].
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. [create] never produces a fiscal book — [CashBookDto.CreateRequestDto]
 * deliberately has no `isFiscal` field, so `isFiscal = false` is hardcoded here. [update] can never
 * flip `isFiscal` either, for the same reason, and additionally refuses to deactivate a book that
 * would strand cash: the fiscal book can never be deactivated, and a non-fiscal book can only be
 * deactivated while its balance is zero.
 *
 * Every response carries the shop's ISO currency, resolved **once per request** outside the transaction
 * from the same `IShopConfigurationManager.getDefaultCurrency()` the Kassenbuch summary uses, so a
 * book with no entries in the client's viewed period still renders its balance in the right unit.
 *
 * Each method is one [Transactor.run]; the configuration writes ([create], [update], [setSigningTerminal]) run in a
 * write transaction. [setSigningTerminal] writes its audit row through [OperationAuditor] after the transaction, on
 * success and on refusal alike.
 */
package org.example.project.features.kassenbuch.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.kassenbuch.domain.SigningTerminalEligibility
import org.example.project.features.kassenbuch.domain.models.CashBookChange
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBook
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.CashBookService
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.terminal.domain.models.TerminalRecord
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.log.AuditEntityRef

class CashBookServiceImpl(
    private val books: CashBookRecordRepository,
    private val kassenbuch: KassenbuchRecordRepository,
    private val shops: ShopInfoRepository,
    private val terminals: TerminalRepository,
    private val configManager: IShopConfigurationManager,
    private val auditor: OperationAuditor,
    private val tx: Transactor,
) : CashBookService {
    override suspend fun list(includeInactive: Boolean): List<CashBookDto.ResponseDto> {
        val currency = configManager.getDefaultCurrency()
        return tx.run {
            books.findByShop(defaultShopId(), includeInactive).map { it.toResponseDto(currency) }
        }
    }

    override suspend fun create(request: CashBookDto.CreateRequestDto): CashBookDto.ResponseDto {
        val currency = configManager.getDefaultCurrency()
        return tx.run(write = true) {
            val shopId = defaultShopId()
            val name = request.name.trim()
            requireUniqueName(shopId, name, exceptBookId = null)
            books
                .create(
                    NewCashBook(
                        shopId = shopId,
                        name = name,
                        isFiscal = false,
                        datevAccount = request.datevAccount,
                        kost1 = request.kost1,
                        kost2 = request.kost2,
                        closeInterval = request.closeInterval,
                    ),
                ).toResponseDto(currency)
        }
    }

    override suspend fun update(
        bookId: Long,
        request: CashBookDto.UpdateRequestDto,
    ): CashBookDto.ResponseDto {
        val currency = configManager.getDefaultCurrency()
        return tx.run(write = true) {
            val book = books.findById(bookId) ?: throw bookNotFound(bookId)

            if (!request.isActive) {
                requireDeactivatable(book)
            }

            val name = request.name.trim()
            requireUniqueName(book.shopId, name, exceptBookId = book.id)

            val change =
                CashBookChange(
                    name = name,
                    datevAccount = request.datevAccount,
                    closeInterval = request.closeInterval,
                    kost1 = request.kost1,
                    kost2 = request.kost2,
                    isActive = request.isActive,
                    sortOrder = request.sortOrder,
                )
            val updated = books.update(bookId, change) ?: throw bookNotFound(bookId)
            updated.toResponseDto(currency)
        }
    }

    /**
     * Refuses a name another book of shop [shopId] already carries — compared trimmed and
     * case-insensitively, so "Tresor", "tresor" and " Tresor " are one name (409).
     *
     * Deactivated books count too. A deactivated book's name still labels its historic entries, its
     * closes and the exports that name the book, and re-activating it (which is never blocked) would
     * otherwise leave two identically named ledgers side by side — the operator could no longer tell
     * which one a Kassensturz or a Geldtransit targets. Re-activate the old book, or pick another
     * name. [exceptBookId] lets a book keep (or re-case) its own name on edit.
     */
    private fun requireUniqueName(
        shopId: Long,
        name: String,
        exceptBookId: Long?,
    ) {
        val clash =
            books
                .findByShop(shopId, includeInactive = true)
                .firstOrNull { it.id != exceptBookId && it.name.trim().equals(name, ignoreCase = true) }
                ?: return
        val state = if (clash.isActive) "" else ", deactivated"
        throw PosException(
            PosErrorCode.CASH_BOOK_NAME_ALREADY_TAKEN,
            HttpStatusCode.Conflict,
            "A cash book named '${clash.name}' already exists (id=${clash.id}$state)",
        )
    }

    /**
     * The fiscal book can never be deactivated, whatever its balance — a shop must always have
     * one. A non-fiscal book may only be deactivated while its balance is zero; deactivating it
     * otherwise would strand cash in a book no longer visible to daily operation.
     */
    private fun requireDeactivatable(book: CashBookRecord) {
        if (book.isFiscal) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.UnprocessableEntity,
                "'${book.name}' is the fiscal Ladenkasse and can never be deactivated",
            )
        }

        val balance = kassenbuch.currentBalance(book.shopId, book.id)
        if (balance.signum() != 0) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.UnprocessableEntity,
                "Cannot deactivate '${book.name}': its balance is ${balance.toDecimalString()}, not zero",
            )
        }
    }

    override suspend fun signingTerminalCandidates(bookId: Long): List<CashBookDto.SigningTerminalCandidateDto> {
        val mode = configManager.getTseMode()
        return tx.run {
            val book = books.findById(bookId) ?: throw bookNotFound(bookId)
            if (!book.isFiscal) return@run emptyList()
            terminals
                .getActive()
                .filter { SigningTerminalEligibility.isEligible(it, book.shopId, mode) }
                .map { CashBookDto.SigningTerminalCandidateDto(terminalId = it.id, name = it.name ?: it.clientId, clientId = it.clientId) }
        }
    }

    override suspend fun setSigningTerminal(
        bookId: Long,
        terminalId: Long?,
        actorId: String,
        deviceId: String,
    ): CashBookDto.ResponseDto {
        val currency = configManager.getDefaultCurrency()
        val mode = configManager.getTseMode()
        return auditor.audited(
            AuditSpec(
                context = "setSigningTerminal(bookId=$bookId, terminalId=$terminalId)",
                employeeId = actorId,
                operation = "SET_CASH_BOOK_SIGNING_TERMINAL",
                entityType = "CASH_BOOK",
                deviceId = deviceId,
                auditEntity = { AuditEntityRef(id = it.id.toString(), name = it.name) },
                auditState = { "signingTerminalId=${it.signingTerminalId}" },
            ),
        ) {
            tx.run(write = true) {
                val book = books.findById(bookId) ?: throw bookNotFound(bookId)
                if (!book.isFiscal) throw ineligible("'${book.name}' is not the fiscal Ladenkasse")
                terminalId?.let { requireEligibleTerminal(it, book.shopId, mode) }
                books.setSigningTerminal(bookId, terminalId)
                val stored = books.findById(bookId) ?: throw bookNotFound(bookId)
                stored.toResponseDto(currency)
            }
        }
    }

    private fun requireEligibleTerminal(
        terminalId: Long,
        shopId: Long,
        mode: TseMode,
    ): TerminalRecord {
        val terminal = terminals.findById(terminalId) ?: throw ineligible("terminal $terminalId does not exist")
        SigningTerminalEligibility.reasonIneligible(terminal, shopId, mode)?.let { throw ineligible("terminal ${terminal.clientId}: $it") }
        return terminal
    }

    private fun ineligible(why: String) = PosException(PosErrorCode.CASH_BOOK_SIGNER_INELIGIBLE, HttpStatusCode.Conflict, why)

    /** The id of the default shop (id 1); 404 when it does not exist. Needs the caller's transaction. */
    private fun defaultShopId(): Long =
        shops.findById(1L)?.shopId
            ?: throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "Default shop not found",
            )

    /** The book's response: its balance and, when it has one, its signing terminal's name (one read each). */
    private fun CashBookRecord.toResponseDto(currency: String): CashBookDto.ResponseDto {
        val signer = signingTerminalId?.let { terminals.findById(it) }
        return CashBookDto.ResponseDto(
            id = id,
            name = name,
            isFiscal = isFiscal,
            datevAccount = datevAccount,
            kost1 = kost1,
            kost2 = kost2,
            closeInterval = closeInterval,
            isActive = isActive,
            sortOrder = sortOrder,
            currentBalance = kassenbuch.currentBalance(shopId, id).toDecimalString(),
            currency = currency,
            signingTerminalId = signingTerminalId,
            signingTerminalName = signer?.let { it.name ?: it.clientId },
        )
    }

    private fun bookNotFound(id: Long) = PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, "Cash book with id=$id not found")
}
