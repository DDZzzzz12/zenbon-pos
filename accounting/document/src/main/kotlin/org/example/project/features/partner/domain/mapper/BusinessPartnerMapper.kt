package org.example.project.features.partner.domain.mapper

import org.example.project.core.domain.dto.partner.BusinessPartnerDto
import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.partner.domain.models.PartnerRoleFlags

/**
 * Record → DTO. Pure: the role flags come from `BusinessPartnerRepository.roleFlagsFor` and the IBANs from
 * `SupplierRepository.bankAccountsFor`, both batched by the caller.
 */
fun BusinessPartnerRecord.toDto(
    flags: PartnerRoleFlags,
    knownIbans: List<String>,
): BusinessPartnerDto.ResponseDto =
    BusinessPartnerDto.ResponseDto(
        id = id,
        name = name,
        legalName = legalName,
        vatId = vatId,
        taxNumber = taxNumber,
        street = street,
        zip = zip,
        city = city,
        country = country,
        hasCreditorRole = flags.hasCreditorRole,
        hasDebtorRole = flags.hasDebtorRole,
        knownIbans = knownIbans,
    )
