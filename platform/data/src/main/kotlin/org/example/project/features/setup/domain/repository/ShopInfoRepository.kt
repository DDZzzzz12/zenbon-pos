package org.example.project.features.setup.domain.repository

import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.features.setup.domain.models.ShopInfoRecord

/**
 * Shop information data access. Returns plain [ShopInfoRecord]s; never opens a transaction, so callers
 * run it inside their own. Exceptions propagate to the service layer.
 */
interface ShopInfoRepository {
    /** All shops, newest first (`create_at DESC`). */
    fun findAll(): List<ShopInfoRecord>

    /** The first shop: the lowest shop id, or null when there is none. */
    fun first(): ShopInfoRecord?

    fun findById(shopId: Long): ShopInfoRecord?

    /** Shops whose name contains [query], case-insensitively on every engine (Unicode folding on SQLite via UnicodeLowerFunction), ordered by name. */
    fun findByNameContaining(query: String): List<ShopInfoRecord>

    /** Shops in exactly [city], ordered by name. */
    fun findByCity(city: String): List<ShopInfoRecord>

    /** Shops in exactly [country], ordered by name. */
    fun findByCountry(country: String): List<ShopInfoRecord>

    /**
     * Creates a shop after [ShopInfoDto.CreateShopInfoRequestDto.validate]. Restaurant mode, kiosk mode and
     * logo take the column defaults; `currencyCode` is not stored here (it lives in the shop configuration).
     */
    fun create(request: ShopInfoDto.CreateShopInfoRequestDto): ShopInfoRecord

    /**
     * Partial update: a null request field keeps the stored value; a blank `logoUrl` clears the logo.
     * Returns the updated record, or null when [shopId] is unknown.
     */
    fun update(
        shopId: Long,
        request: ShopInfoDto.UpdateShopInfoRequestDto,
    ): ShopInfoRecord?

    /** @throws IllegalArgumentException if the shop does not exist */
    fun delete(shopId: Long)

    /**
     * Deletes every shop and returns how many rows went. A shop that still has configuration rows is a
     * foreign key violation, exactly as for [delete].
     */
    fun deleteAll(): Int

    fun exists(shopId: Long): Boolean

    fun count(): Long
}
