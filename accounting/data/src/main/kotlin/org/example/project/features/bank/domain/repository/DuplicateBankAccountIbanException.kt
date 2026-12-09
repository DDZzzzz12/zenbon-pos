package org.example.project.features.bank.domain.repository

/**
 * [BankAccountRepository.create] lost on the unique IBAN index: another account already carries the IBAN.
 * [cause] is the engine's constraint violation.
 *
 * The one failure a caller may answer with "this IBAN is taken". It is an [IllegalStateException], so
 * existing catches of that type keep working, but a caller must catch this type, never every
 * `IllegalStateException`: a failed re-read of the inserted row or a driver error is a defect, not a
 * duplicate.
 */
class DuplicateBankAccountIbanException(
    cause: Throwable,
) : IllegalStateException("Duplicate bank account IBAN", cause)
