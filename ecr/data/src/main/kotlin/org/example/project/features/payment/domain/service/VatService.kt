package org.example.project.features.payment.domain.service

import org.example.project.core.domain.dto.setup.VatDto

/**
 * VAT service interface defining business logic operations.
 *
 * Throws [org.example.project.infrastructure.errors.PosException] on errors;
 * the global StatusPages handler converts to application/problem+json.
 * Migrated from Result<T, Error> in Stage B Batch 4.
 */
interface VatService {
    /**
     * Retrieves all VAT rates ordered by VAT class.
     */
    suspend fun getAllVatRates(): List<VatDto.VatResponseDto>

    /**
     * Creates a new VAT rate with validation and German compliance checks.
     */
    suspend fun createVatRate(
        employeeId: String,
        request: VatDto.CreateVatRequestDto,
    ): VatDto.VatResponseDto

    /**
     * Updates an existing VAT rate with validation.
     */
    suspend fun updateVatRate(
        employeeId: String,
        vatId: String,
        request: VatDto.UpdateVatRequestDto,
    ): VatDto.VatResponseDto

    /**
     * Deletes a VAT rate with referential integrity checks.
     *
     * @return The deleted VAT class name
     */
    suspend fun deleteVatRate(
        employeeId: String,
        vatId: String,
    ): String
}
