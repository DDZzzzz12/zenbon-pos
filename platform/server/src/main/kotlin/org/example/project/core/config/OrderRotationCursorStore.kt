package org.example.project.core.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.locks.PlatformLocks
import org.example.project.db.DatabaseEngine
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * The round-robin rotation cursor (`shop_configuration` key `order_rotation_cursor`) on the caller's
 * transaction. Both calls are non-suspend and open no transaction, so a rotation pick can run inside the
 * table open's or the order's own transaction and commit or roll back with it.
 *
 * Both take [PlatformLocks.ORDER_ROTATION_CURSOR] (1003) first, held to the end of the caller's transaction:
 * the advisory lock that replaced the row `FOR UPDATE`, so two first-ever picks cannot both read "no cursor"
 * and a pick never builds on a cursor another transaction has not committed. Lock order: taken after the
 * `r_table` row lock(s) and the rotation pick's in-process lock, before
 * [PlatformLocks.CONFIG_ROW_INSERT] (1004, inside `setSetting` when the row is missing).
 *
 * The cursor never goes through the configuration cache (emu20 NOTE-r, see
 * [ShopConfigurationManager.getOrderRotationCursor]).
 */
class OrderRotationCursorStore(
    private val engine: DatabaseEngine,
    private val configRepository: ConfigurationRepository,
    private val shopInfoRepository: ShopInfoRepository,
) {
    private val logger = LoggerFactory.getLogger(OrderRotationCursorStore::class.java)

    /**
     * The last-assigned employee id, read from the row under the cursor lock; creates the row with its default
     * when it is missing. Null when there is no shop or the cursor was never set.
     */
    fun lockedRead(): UUID? {
        val shopId = shopInfoRepository.first()?.shopId ?: return null
        val key = ConfigKey.ORDER_ROTATION_CURSOR.key
        engine.writeLock.lock(PlatformLocks.ORDER_ROTATION_CURSOR)
        val value =
            configRepository.getSetting(shopId, key)
                ?: run {
                    configRepository.setSetting(shopId, ConfigKey.ORDER_ROTATION_CURSOR, ConfigKey.ORDER_ROTATION_CURSOR.defaultValue)
                    configRepository.getSetting(shopId, key)
                }
        val raw = (value as? JsonObject)?.get("lastAssignedEmployeeId")?.jsonPrimitive?.contentOrNull
        return raw?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    }

    /**
     * Writes the cursor under the cursor lock; null resets it.
     *
     * @throws IllegalStateException when there is no shop
     */
    fun write(employeeId: UUID?) {
        val shop =
            shopInfoRepository.first()
                ?: throw IllegalStateException("No shop found in database")
        engine.writeLock.lock(PlatformLocks.ORDER_ROTATION_CURSOR)
        val cursorJson = """{"lastAssignedEmployeeId":${if (employeeId == null) "null" else "\"$employeeId\""}}"""
        configRepository.setSetting(shop.shopId, ConfigKey.ORDER_ROTATION_CURSOR, cursorJson)
        logger.debug("OrderRotationCursorStore.write: cursor={}", employeeId)
    }
}
