/**
 * VAT record to DTO mapping.
 */
package org.example.project.features.setup.mapper

import org.example.project.core.domain.dto.setup.VatDto
import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

/**
 * The API response for one VAT rate; [VatRecord.vatRate] is a fraction, the percentage has two decimals (`19.00%`).
 * [isReferenced] is `!VatRepository.canDelete` where the caller read it, false for a rate just created.
 */
fun VatRecord.toVatResponse(isReferenced: Boolean = false): VatDto.VatResponseDto {
    val rate = vatRate.toBigDecimal()
    return VatDto.VatResponseDto(
        vatId = id,
        vatClass = vatClass,
        vatRate = rate.toDouble(),
        vatPercentage = "${(rate * BigDecimal("100")).setScale(2)}%",
        isReferenced = isReferenced,
    )
}
