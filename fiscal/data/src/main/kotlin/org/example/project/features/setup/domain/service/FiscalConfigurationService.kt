package org.example.project.features.setup.domain.service

import org.example.project.core.domain.dto.setup.ShopConfigurationDto

/**
 * The fiscal area's shop settings: the cash book that receives the daily takings, the Kassenbuch
 * Beleg-date age limit and the Kassenmeldung record. Writes refresh the shop configuration cache after
 * their commit.
 */
interface FiscalConfigurationService {
    /**
     * Sets the book each Z-Bon moves the day's takings into; null switches the transfer off.
     *
     * @throws org.example.project.infrastructure.errors.PosException 404 when [targetId] names no active
     *   book (an inactive book is not listed, so it answers 404 as well), 422 when it names the fiscal
     *   Ladenkasse.
     */
    suspend fun setCashBookTransferTarget(
        shopId: Long,
        targetId: Long?,
    )

    /**
     * Sets how many days back a new cash-book entry's Beleg date may lie.
     *
     * @throws org.example.project.infrastructure.errors.PosException 422 when [maxAgeDays] lies outside
     *   `KassenbuchBelegDateRule.ALLOWED_MAX_AGE_DAYS`.
     */
    suspend fun setKassenbuchBelegAge(
        shopId: Long,
        maxAgeDays: Int,
    )

    /**
     * The Kassenmeldung record of [shopId]: shop details, the eAS configuration and live TSE data. An
     * unreachable TSE leaves the TSE fields null (or config-derived) rather than failing.
     *
     * @throws NoSuchElementException when the shop does not exist.
     */
    suspend fun kassenMeldung(shopId: Long): ShopConfigurationDto.KassenMeldungResponseDto
}
