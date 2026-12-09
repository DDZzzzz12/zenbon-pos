package org.example.project.features.supplier.domain.mapper

import org.example.project.core.domain.dto.supplier.SupplierDto
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.utils.formatter.toDecimalString
import java.math.BigDecimal

/**
 * Record → DTO. Pure: runs no query.
 *
 * Identity (name, address, tax ids, contact) is read from the party: one company we both buy from and
 * sell to has a single identity, and the party is where it lives.
 *
 * [knownIbans] are the party's IBANs in account id order (`SupplierRepository.bankAccountsFor`).
 * [openTotal] and [ytdSpend] are the computed aggregates (see `SupplierRepository.openTotalsFor` /
 * `ytdSpendFor`); they default to zero so a caller that has no aggregate for this supplier still renders
 * "0.00" rather than a blank.
 */
fun SupplierRecord.toDto(
    knownIbans: List<String>,
    openTotal: BigDecimal = BigDecimal.ZERO,
    ytdSpend: BigDecimal = BigDecimal.ZERO,
    currency: String = "EUR",
): SupplierDto.ResponseDto =
    SupplierDto.ResponseDto(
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
        creditorNo = creditorNo,
        sepaCreditorId = sepaCreditorId,
        defaultAccountNo = defaultAccountNo,
        defaultBuCode = defaultBuCode,
        defaultCostCenter = defaultCostCenter,
        paymentTermsDays = paymentTermsDays,
        isProvisional = isProvisional,
        isActive = isActive,
        notes = notes,
        knownIbans = knownIbans,
        openTotal = openTotal.toDecimalString(),
        ytdSpend = ytdSpend.toDecimalString(),
        currency = currency,
    )
