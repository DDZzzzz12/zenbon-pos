package org.example.project.features.bank.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.bank.BankAccountDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.bank.data.repository.canonicalIban
import org.example.project.features.bank.domain.mapper.toDto
import org.example.project.features.bank.domain.mapper.toUnassignedDto
import org.example.project.features.bank.domain.models.BankAccountRecord
import org.example.project.features.bank.domain.models.NewBankAccount
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.features.bank.domain.repository.DuplicateBankAccountIbanException
import org.example.project.features.bank.domain.service.BankAccountService
import org.example.project.features.document.domain.models.BankStatementRecord
import org.example.project.features.document.domain.models.BankStatementTransactionRecord
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.toDecimalString

/**
 * See [BankAccountService]. Every method maps inside its own [Transactor.run].
 *
 * Accounts and statements both run on records ([repository], [statements]), so the service works on any
 * `DatabaseEngine`. The statement reads are batched: one statement query for every listed account, and one
 * entry count for every statement of an account.
 */
class BankAccountServiceImpl(
    private val repository: BankAccountRepository,
    private val resolver: StatementAccountResolver,
    private val shops: ShopInfoRepository,
    private val statements: BankStatementRecordRepository,
    private val tx: Transactor,
) : BankAccountService {
    override suspend fun list(): BankAccountDto.ListResponseDto =
        tx.run {
            val accounts = repository.listActive()
            val statementsByAccount = statements.statementsOfAccounts(accounts.map { it.id })
            BankAccountDto.ListResponseDto(
                items = accounts.map { it.toDtoWithStatements(statementsByAccount[it.id].orEmpty()) },
                unassigned = statements.unassigned().map { it.toUnassignedDto() },
            )
        }

    override suspend fun get(id: Long): BankAccountDto.ResponseDto = tx.run { requireAccount(id).toDtoWithStatements() }

    override suspend fun create(request: BankAccountDto.CreateRequestDto): BankAccountDto.ResponseDto {
        rejectInvalid(request.validate())
        return tx.run(write = true) {
            requireIbanFree(request.iban)
            createAccount(request).toDtoWithStatements()
        }
    }

    override suspend fun assignStatement(
        statementId: Long,
        request: BankAccountDto.AssignStatementRequestDto,
    ): BankAccountDto.ResponseDto =
        tx.run(write = true) {
            statements.findById(statementId) ?: throw notFound("Bank statement $statementId not found")
            val account = requireAccount(request.bankAccountId)
            // Manual: overwrites whatever the resolver or an earlier hand assigned.
            statements.assign(statementId, account.id)
            account.toDtoWithStatements()
        }

    override suspend fun resolveUnassigned(): Int = tx.run(write = true) { resolver.resolveUnassigned().resolved }

    override suspend fun statementsFor(bankAccountId: Long): BankAccountDto.StatementListResponseDto =
        tx.run {
            val account = requireAccount(bankAccountId)
            val ofAccount = statementsInPeriodOrder(account.id)
            // The same computation the list endpoint's `continuityBreaks` reports, over the same
            // ordering — one source of truth for "a statement is missing here", two renderings.
            val breaks = findContinuityBreaks(ofAccount.map { it.toBalanceLink() }).toSet()
            val counts = statements.transactionCounts(ofAccount.map { it.id })
            BankAccountDto.StatementListResponseDto(
                bankAccountId = account.id,
                iban = account.iban,
                items = ofAccount.map { it.toStatementDto(counts[it.id] ?: 0L, isBreak = it.id in breaks) },
            )
        }

    override suspend fun statementTransactions(
        bankAccountId: Long,
        statementId: Long,
        limit: Int,
        offset: Long,
    ): BankAccountDto.StatementTransactionListResponseDto =
        tx.run {
            val account = requireAccount(bankAccountId)
            val statement =
                statements.findById(statementId)?.takeIf { it.bankAccountId == account.id }
                    ?: throw PosException(
                        PosErrorCode.RESOURCE_NOT_FOUND,
                        HttpStatusCode.NotFound,
                        "No statement $statementId on bank account $bankAccountId",
                    )
            BankAccountDto.StatementTransactionListResponseDto(
                statementId = statement.id,
                // Value date is what a bank statement is read down, and the id tiebreak keeps the paging
                // stable when several bookings share a date — without it the engine picks, and page 2 can
                // repeat or skip a row. Both are the repository's order.
                items = statements.transactionPage(statement.id, limit, offset).map { it.toTransactionDto(statement.currency) },
                total = statements.countTransactions(statement.id),
                offset = offset,
            )
        }

    /**
     * [BankAccountDto.StatementTransactionDto.openAmount] falls back to the full amount, the same
     * rule the Zuordnung queue applies: a NULL `open_amount` means nobody has computed a residual
     * yet, so the whole booking is still waiting to be assigned.
     */
    private fun BankStatementTransactionRecord.toTransactionDto(statementCurrency: String): BankAccountDto.StatementTransactionDto =
        BankAccountDto.StatementTransactionDto(
            transactionId = id,
            bookingDate = bookingDate.toString(),
            valueDate = valueDate.toString(),
            amount = amount.toDecimalString(),
            openAmount = (openAmount ?: amount).toDecimalString(),
            currency = currency.ifBlank { statementCurrency },
            creditDebit = creditDebit,
            counterpartyName = counterpartyName,
            counterpartyIban = counterpartyIban,
            // The structured reference is a machine key (an ISO creditor reference); the
            // unstructured line is what the payer actually typed, so it reads first.
            remittance = remittanceUnstructured ?: remittanceStructuredRef,
            duplicateOfTransactionId = duplicateOfTransactionId,
        )

    /**
     * Balances cross the wire as strings, never numbers — `platform/money/README.md`. `toDecimalString` pins
     * scale 2, which is what a balance is read as; the column's four decimals are a parser artefact,
     * not something a bank prints.
     */
    private fun BankStatementRecord.toStatementDto(
        transactionCount: Long,
        isBreak: Boolean,
    ): BankAccountDto.StatementDto =
        BankAccountDto.StatementDto(
            statementId = id,
            statementNumber = statementNumber,
            statementDate = statementDate?.toString(),
            periodStart = periodStart?.toString(),
            periodEnd = periodEnd?.toString(),
            openingBalance = openingBalance?.toDecimalString(),
            closingBalance = closingBalance?.toDecimalString(),
            currency = currency,
            transactionCount = transactionCount,
            sourceDocumentId = sourceDocumentId,
            continuityBreak = isBreak,
            overlappingStatementId = overlappingStatementId,
        )

    /**
     * The statements of one account, **ordered by `periodStart`, then `statementDate`, then `id`** —
     * a stable order matters, because an unstable one invents continuity breaks that are not there.
     * A missing value sorts first, on every engine (the repository's period order).
     */
    private fun statementsInPeriodOrder(accountId: Long): List<BankStatementRecord> = statements.statementsOfAccounts(listOf(accountId))[accountId].orEmpty()

    private fun BankAccountRecord.toDtoWithStatements(): BankAccountDto.ResponseDto = toDtoWithStatements(statementsInPeriodOrder(id))

    /** [ofAccount] is this account's statements in period order. */
    private fun BankAccountRecord.toDtoWithStatements(ofAccount: List<BankStatementRecord>): BankAccountDto.ResponseDto =
        toDto(
            statementCount = ofAccount.size.toLong(),
            continuityBreaks = findContinuityBreaks(ofAccount.map { it.toBalanceLink() }),
        )

    private fun BankStatementRecord.toBalanceLink(): StatementBalanceLink =
        StatementBalanceLink(
            statementId = id,
            openingBalance = openingBalance,
            closingBalance = closingBalance,
            overlapsStatementId = overlappingStatementId,
        )

    private fun requireAccount(id: Long): BankAccountRecord = repository.findById(id) ?: throw notFound("Bank account $id not found")

    /**
     * Accounts hang off a shop, and the installation has exactly one. Missing means the setup wizard
     * has not run, which is a precondition failure rather than a bad request.
     */
    private fun requireShop(): ShopInfoRecord =
        shops.first()
            ?: throw PosException(
                PosErrorCode.RESOURCE_NOT_FOUND,
                HttpStatusCode.NotFound,
                "No shop configured — complete setup before adding bank accounts",
            )

    /**
     * `bank_account.iban`'s unique index would otherwise surface as a unique-violation `SQLException` and a
     * bare 500. Checked here rather than caught, because the seeder auto-creates the shop's own
     * account on start: a manager typing in one that already exists is routine, not exceptional.
     */
    private fun requireIbanFree(iban: String) {
        val owner = repository.findByIban(iban) ?: return
        throw PosException(
            PosErrorCode.BANK_ACCOUNT_IBAN_TAKEN,
            HttpStatusCode.Conflict,
            "Bank account ${owner.id} already carries IBAN ${owner.iban}",
        )
    }

    /**
     * The check in [requireIbanFree] is not atomic with the insert; a concurrent create loses on the unique
     * index, which the repository reports as a [DuplicateBankAccountIbanException] — the same 409, naming the
     * IBAN as stored and keeping the violation as the cause. Only that signal: any other failure of the insert
     * is a defect and must not read as "this IBAN is taken".
     */
    private fun createAccount(request: BankAccountDto.CreateRequestDto): BankAccountRecord =
        try {
            repository.create(
                NewBankAccount(
                    shopId = requireShop().shopId,
                    iban = request.iban,
                    bic = request.bic,
                    bankName = request.bankName,
                    accountHolder = request.accountHolder,
                    ledgerAccount = request.ledgerAccount,
                    currency = request.currency,
                ),
            )
        } catch (e: DuplicateBankAccountIbanException) {
            throw PosException(
                PosErrorCode.BANK_ACCOUNT_IBAN_TAKEN,
                HttpStatusCode.Conflict,
                "A bank account with IBAN ${canonicalIban(request.iban)} already exists",
                cause = e,
            )
        }

    private fun rejectInvalid(fields: List<String>) {
        if (fields.isEmpty()) return
        throw PosException(
            PosErrorCode.INVALID_REQUEST,
            HttpStatusCode.BadRequest,
            "Invalid bank account: ${fields.joinToString()}",
        )
    }

    private fun notFound(message: String) = PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, message)
}
