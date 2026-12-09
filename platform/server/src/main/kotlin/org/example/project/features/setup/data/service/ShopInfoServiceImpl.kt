/**
 * Implementation of ShopInfoService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from Result<T, Error> in Stage B Batch 4.
 */
package org.example.project.features.setup.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.setup.domain.service.ShopIdentityChangeGuard
import org.example.project.features.setup.domain.service.ShopInfoService
import org.example.project.features.setup.mapper.fromRecord
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.slf4j.LoggerFactory

/**
 * Concrete implementation of business operations including validation,
 * data transformation, and coordination with the repository layer.
 */
class ShopInfoServiceImpl(
    private val repository: ShopInfoRepository,
    private val identityGuard: ShopIdentityChangeGuard,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : ShopInfoService {
    private val logger = LoggerFactory.getLogger(ShopInfoServiceImpl::class.java)

    override suspend fun getAllShopInfo(): List<ShopInfoDto.ShopInfoResponseDto> =
        tx.run {
            val shops = repository.findAll()
            logger.info("getAllShopInfo: retrieved {} records", shops.size)
            shops.map { ShopInfoDto.ShopInfoResponseDto.fromRecord(it) }
        }

    override suspend fun firstShopName(): String? = tx.run { repository.first()?.shopName }

    override suspend fun getShopInfoById(shopId: Long): ShopInfoDto.ShopInfoResponseDto? {
        if (shopId <= 0) throw validationFailed("Shop ID must be positive")
        return tx.run {
            repository.findById(shopId)?.let { ShopInfoDto.ShopInfoResponseDto.fromRecord(it) }
        }
    }

    override suspend fun searchShopInfoByName(query: String): List<ShopInfoDto.ShopInfoResponseDto> {
        if (query.isBlank()) throw validationFailed("Search query cannot be blank")
        if (query.length < 2) throw validationFailed("Search query must be at least 2 characters long")
        return tx.run {
            repository.findByNameContaining(query.trim()).map {
                ShopInfoDto.ShopInfoResponseDto.fromRecord(it)
            }
        }
    }

    override suspend fun getShopInfoByCity(city: String): List<ShopInfoDto.ShopInfoResponseDto> {
        if (city.isBlank()) throw validationFailed("City name cannot be blank")
        return tx.run {
            repository.findByCity(city.trim()).map { ShopInfoDto.ShopInfoResponseDto.fromRecord(it) }
        }
    }

    override suspend fun getShopInfoByCountry(country: String): List<ShopInfoDto.ShopInfoResponseDto> {
        if (country.isBlank()) throw validationFailed("Country name cannot be blank")
        return tx.run {
            repository.findByCountry(country.trim()).map { ShopInfoDto.ShopInfoResponseDto.fromRecord(it) }
        }
    }

    override suspend fun createShopInfo(
        employeeId: String,
        request: ShopInfoDto.CreateShopInfoRequestDto,
    ): ShopInfoDto.ShopInfoResponseDto {
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "createShopInfo(employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.SHOP_INFO,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.shopId.toString(), dto.shopName, "Created shop info '${dto.shopName}'")
                        },
                    ),
            ) {
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw shopInfoInvalid(e.message ?: "Invalid request")
                }

                // Check for duplicate shop names in the same city
                request.shopCity?.let { city ->
                    val existingShops = repository.findByCity(city)
                    val duplicateName =
                        existingShops.any {
                            it.shopName.equals(request.shopName, ignoreCase = true)
                        }
                    if (duplicateName) {
                        throw shopNameAlreadyTaken(request.shopName, city)
                    }
                }

                ShopInfoDto.ShopInfoResponseDto.fromRecord(repository.create(request))
            }
        logger.info("createShopInfo: created shopId={}", response.shopId)
        NotificationService.notifyDataChange(
            ChangeEntityType.SHOP_INFO,
            DataChangeOperation.CREATED,
            response.shopId,
            excludeEmployeeId = employeeId,
        )
        return response
    }

    override suspend fun updateShopInfo(
        employeeId: String,
        shopId: Long,
        request: ShopInfoDto.UpdateShopInfoRequestDto,
    ): ShopInfoDto.ShopInfoResponseDto {
        var changed = false
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "updateShopInfo(shopId=$shopId, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.SHOP_INFO,
                        logOperation = LogOperation.UPDATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.shopId.toString(), dto.shopName, "Updated shop info '${dto.shopName}'")
                        },
                    ),
            ) {
                if (shopId <= 0) throw validationFailed("Shop ID must be positive")

                // Nothing to apply: answer with the current shop (still logged, as before), no hint.
                if (!request.hasChanges()) {
                    logger.warn("updateShopInfo: no changes for shopId={}", shopId)
                    val unchanged = repository.findById(shopId) ?: throw shopInfoNotFound(shopId)
                    return@mutate ShopInfoDto.ShopInfoResponseDto.fromRecord(unchanged)
                }

                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw shopInfoInvalid(e.message ?: "Invalid request")
                }

                // DSFinV-K closing duty and freeze-on-edit (KABS-2, round-6 C5) live behind the
                // guard port; it runs here, in this transaction, before anything is written.
                val current = repository.findById(shopId) ?: throw shopInfoNotFound(shopId)
                identityGuard.beforeUpdate(current, request)

                // Check for duplicate shop names in the same city if updating name or city
                if (request.shopName != null || request.shopCity != null) {
                    val newName = request.shopName ?: current.shopName
                    val newCity = request.shopCity ?: current.shopCity

                    val otherShops = repository.findByCity(newCity).filter { it.shopId != shopId }
                    if (otherShops.any { it.shopName.equals(newName, ignoreCase = true) }) {
                        throw shopNameAlreadyTaken(newName, newCity)
                    }
                }

                val updated = repository.update(shopId, request) ?: throw shopInfoNotFound(shopId)
                changed = true
                ShopInfoDto.ShopInfoResponseDto.fromRecord(updated)
            }
        if (!changed) return response
        logger.info("updateShopInfo: updated shopId={}", shopId)
        NotificationService.notifyDataChange(
            ChangeEntityType.SHOP_INFO,
            DataChangeOperation.UPDATED,
            shopId,
            excludeEmployeeId = employeeId,
        )
        return response
    }

    override suspend fun deleteShopInfo(
        employeeId: String,
        shopId: Long,
    ): String {
        val shopName =
            auditor.mutate(
                spec = AuditSpec(context = "deleteShopInfo(shopId=$shopId, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.SHOP_INFO,
                        logOperation = LogOperation.DELETE,
                        extractLogData = { name ->
                            EntryLogData(shopId.toString(), name, "Deleted shop info '$name'")
                        },
                    ),
            ) {
                if (shopId <= 0) throw validationFailed("Shop ID must be positive")

                val shop = repository.findById(shopId) ?: throw shopInfoNotFound(shopId)
                repository.delete(shopId)
                shop.shopName
            }
        logger.info("deleteShopInfo: deleted shopId={}", shopId)
        NotificationService.notifyDataChange(
            ChangeEntityType.SHOP_INFO,
            DataChangeOperation.DELETED,
            shopId,
            excludeEmployeeId = employeeId,
        )
        return shopName
    }

    override suspend fun shopInfoExists(shopId: Long): Boolean {
        if (shopId <= 0) throw validationFailed("Shop ID must be positive")
        return tx.run { repository.exists(shopId) }
    }

    override suspend fun hasShopInfo(): Boolean =
        tx.run {
            repository.count() > 0
        }

    // --- PosException helpers ---

    private fun shopInfoNotFound(id: Long) =
        PosException(
            PosErrorCode.SHOP_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Shop with id=$id not found",
        )

    private fun shopNameAlreadyTaken(
        name: String,
        city: String,
    ) = PosException(
        PosErrorCode.SHOP_NAME_ALREADY_TAKEN,
        HttpStatusCode.Conflict,
        "Shop name '$name' already taken in city '$city'",
    )

    private fun shopInfoInvalid(msg: String) =
        PosException(
            PosErrorCode.SHOP_INFO_INVALID,
            HttpStatusCode.BadRequest,
            msg,
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
