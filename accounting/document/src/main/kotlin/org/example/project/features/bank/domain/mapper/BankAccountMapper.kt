package org.example.project.features.bank.domain.mapper

import org.example.project.core.domain.dto.bank.BankAccountDto
import org.example.project.features.bank.domain.models.BankAccountRecord
import org.example.project.features.document.domain.models.BankStatementRecord

/**
 * Record → DTO. Reads no database.
 *
 * [statementCount] and [continuityBreaks] are passed in rather than computed here — the mapper stays
 * free of queries, and the ordering the continuity check depends on is the service's business.
 */
fun BankAccountRecord.toDto(
    statementCount: Long = 0,
    continuityBreaks: List<Long> = emptyList(),
): BankAccountDto.ResponseDto =
    BankAccountDto.ResponseDto(
        id = id,
        iban = iban,
        bic = bic,
        bankName = bankName,
        accountHolder = accountHolder,
        ledgerAccount = ledgerAccount,
        currency = currency,
        isActive = isActive,
        statementCount = statementCount,
        continuityBreaks = continuityBreaks,
    )

/**
 * A statement no account of ours claims.
 *
 * [BankAccountDto.UnassignedStatementDto.assertedIban] is the bank's own text, deliberately
 * un-canonicalised: it is what an operator has to recognise before deciding which account it is.
 */
fun BankStatementRecord.toUnassignedDto(): BankAccountDto.UnassignedStatementDto =
    BankAccountDto.UnassignedStatementDto(
        statementId = id,
        assertedIban = accountIban,
        bankName = bankName,
        statementDate = statementDate?.toString(),
    )
