/**
 * Pfand (deposit) type service.
 *
 * Owns the two system-managed backing products per type: creating a type seeds a
 * deposit charge + a deposit return product (ProductType.OTHERS, hidden "PFAND"
 * category); updating reprices/renames them; deactivating deactivates them. The
 * VAT class is validated against the configured Vat rows (spec §2/§4).
 *
 * Each method runs in one [Transactor] transaction (writes with `write = true`).
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.pfand.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.pfand.PfandTypeDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.pfand.domain.models.PfandTypeChange
import org.example.project.features.pfand.domain.repository.PfandBackingProductRepository
import org.example.project.features.pfand.domain.repository.PfandTypeRepository
import org.example.project.features.pfand.domain.service.PfandTypeService
import org.example.project.features.pfand.mapper.toResponse
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.money.Decimal

class PfandTypeServiceImpl(
    private val repository: PfandTypeRepository,
    private val backing: PfandBackingProductRepository,
    private val vats: VatRepository,
    private val tx: Transactor,
) : PfandTypeService {
    override suspend fun list(includeInactive: Boolean): List<PfandTypeDto.PfandTypeResponseDto> =
        tx.run {
            repository.list(includeInactive).map { it.toResponse() }
        }

    override suspend fun create(request: PfandTypeDto.CreatePfandTypeRequestDto): PfandTypeDto.PfandTypeResponseDto =
        tx.run(write = true) {
            val errors = request.validate()
            if (errors.isNotEmpty()) throw badRequest(errors.first())
            requireVatRowExists(request.vatClass)
            val name = request.name.trim()
            if (repository.findActiveByName(name) != null) {
                throw PosException(PosErrorCode.VALIDATION_FAILED, HttpStatusCode.Conflict, "A Pfand type named '$name' already exists")
            }
            val type = repository.create(name, Decimal.parse(request.depositValue), request.vatClass)
            backing.seed(type)
            type.toResponse()
        }

    override suspend fun update(
        id: Long,
        request: PfandTypeDto.UpdatePfandTypeRequestDto,
    ): PfandTypeDto.PfandTypeResponseDto =
        tx.run(write = true) {
            val errors = request.validate()
            if (errors.isNotEmpty()) throw badRequest(errors.first())
            requireVatRowExists(request.vatClass)
            val change =
                PfandTypeChange(
                    name = request.name.trim(),
                    depositValue = Decimal.parse(request.depositValue),
                    vatClass = request.vatClass,
                    isActive = request.isActive,
                )
            val type = repository.update(id, change) ?: throw notFound(id)
            backing.sync(type)
            type.toResponse()
        }

    override suspend fun deactivate(id: Long): Unit =
        tx.run(write = true) {
            if (!repository.deactivate(id)) throw notFound(id)
            backing.deactivate(id)
        }

    // --- helpers ---

    private fun requireVatRowExists(vatClass: String) {
        if (!vats.exists(vatClass)) {
            throw badRequest("VAT class '$vatClass' is not configured for this shop")
        }
    }

    private fun badRequest(msg: String) = PosException(PosErrorCode.VALIDATION_FAILED, HttpStatusCode.BadRequest, msg)

    private fun notFound(id: Long) = PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, "Pfand type $id not found")
}
