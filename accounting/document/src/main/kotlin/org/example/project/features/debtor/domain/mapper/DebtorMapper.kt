package org.example.project.features.debtor.domain.mapper

import org.example.project.core.domain.dto.debtor.DebtorDto
import org.example.project.features.debtor.domain.models.DebtorRecord

/**
 * Record → wire. Pure: runs no query.
 *
 * Identity (name, address, tax ids, contact) comes from the party; the debtor-specific fields below it — debtor
 * number, revenue account, e-invoice format — stay on the role, because they describe how we invoice this
 * company, not who it is.
 *
 * [salesInvoiceCount] is passed in rather than read here: the mapper runs no query, and the service reads the
 * count in its own transaction.
 */
fun DebtorRecord.toDto(salesInvoiceCount: Long = 0): DebtorDto.ResponseDto =
    DebtorDto.ResponseDto(
        id = id,
        name = party.name,
        legalName = party.legalName,
        vatId = party.vatId,
        taxNumber = party.taxNumber,
        street = party.street,
        zip = party.zip,
        city = party.city,
        country = party.country,
        email = party.email,
        phone = party.phone,
        debtorNo = debtorNo,
        paymentTermsDays = paymentTermsDays,
        defaultRevenueAccountNo = defaultRevenueAccountNo,
        defaultBuCode = defaultBuCode,
        isActive = isActive,
        notes = notes,
        salesInvoiceCount = salesInvoiceCount,
        einvoiceFormat = einvoiceFormat,
    )
