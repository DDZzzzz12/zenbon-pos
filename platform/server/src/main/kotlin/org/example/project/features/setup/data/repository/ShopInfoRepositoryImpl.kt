package org.example.project.features.setup.data.repository

import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.db.DatabaseEngine
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.platform.db.PlatformDatabases
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory

/**
 * [ShopInfoRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 */
class ShopInfoRepositoryImpl(
    private val engine: DatabaseEngine,
) : ShopInfoRepository {
    private val logger = LoggerFactory.getLogger(ShopInfoRepositoryImpl::class.java)
    private val queries = PlatformDatabases.create(engine.driver).shopInfoQueries

    override fun findAll(): List<ShopInfoRecord> = queries.selectAll(::toRecord).executeAsList()

    override fun first(): ShopInfoRecord? = queries.selectFirst(::toRecord).executeAsOneOrNull()

    override fun findById(shopId: Long): ShopInfoRecord? = queries.selectById(shopId, ::toRecord).executeAsOneOrNull()

    override fun findByNameContaining(query: String): List<ShopInfoRecord> = queries.selectByNameContaining(query, ::toRecord).executeAsList()

    override fun findByCity(city: String): List<ShopInfoRecord> = queries.selectByCity(city, ::toRecord).executeAsList()

    override fun findByCountry(country: String): List<ShopInfoRecord> = queries.selectByCountry(country, ::toRecord).executeAsList()

    override fun create(request: ShopInfoDto.CreateShopInfoRequestDto): ShopInfoRecord {
        request.validate()
        logger.info("Creating new shop information for shop: ${request.shopName}")

        queries.insert(
            shopName = request.shopName,
            companyName = request.companyName,
            shopAddress = request.shopAddress,
            shopCity = request.shopCity,
            zipCode = request.zipCode.toLong(),
            ustIdNr = request.ustIdNr,
            shopCountry = request.shopCountry,
            shopPhone = request.shopPhone,
            shopTaxNumber = request.shopTaxNumber,
            shopBankName = request.shopBankName,
            shopBankBic = request.shopBankBic,
            shopBankIban = request.shopBankIBAN,
            shopEmail = request.shopEmail,
            shopTimezone = request.shopTimezone,
            shopWebsite = request.shopWebsite,
            createAt = currentTimeStamp(),
        )
        val shopId = engine.sql.lastInsertId()
        return checkNotNull(findById(shopId)) { "Created shop $shopId not found" }
    }

    override fun update(
        shopId: Long,
        request: ShopInfoDto.UpdateShopInfoRequestDto,
    ): ShopInfoRecord? {
        request.validate()
        logger.info("Updating shop information for shop ID: $shopId")

        if (!exists(shopId)) return null
        queries.update(
            shopName = request.shopName,
            companyName = request.companyName,
            shopAddress = request.shopAddress,
            shopCity = request.shopCity,
            zipCode = request.zipCode?.toLong(),
            ustIdNr = request.ustIdNr,
            shopCountry = request.shopCountry,
            shopPhone = request.shopPhone,
            shopTaxNumber = request.shopTaxNumber,
            shopBankName = request.shopBankName,
            shopBankBic = request.shopBankBic,
            shopBankIban = request.shopBankIBAN,
            shopEmail = request.shopEmail,
            shopTimezone = request.shopTimezone,
            shopWebsite = request.shopWebsite,
            restaurantMode = request.restaurantMode,
            kioskMode = request.kioskMode,
            logoUrl = request.logoUrl?.let { if (it.isBlank()) "" else it },
            shopId = shopId,
        )
        logger.info("Updated shop information for shop ID: $shopId")
        return findById(shopId)
    }

    override fun delete(shopId: Long) {
        logger.info("Deleting shop information for shop ID: $shopId")
        require(exists(shopId)) { "Shop not found: $shopId" }
        queries.deleteById(shopId)
        logger.info("Deleted shop information for shop ID: $shopId")
    }

    override fun deleteAll(): Int {
        logger.warn("Deleting all shop information")
        return queries.deleteAll().value.toInt()
    }

    override fun exists(shopId: Long): Boolean = findById(shopId) != null

    override fun count(): Long = queries.countAll().executeAsOne()

    @Suppress("LongParameterList")
    private fun toRecord(
        shopId: Long,
        shopName: String,
        companyName: String?,
        shopAddress: String,
        shopCity: String,
        zipCode: Long,
        ustIdNr: String?,
        shopCountry: String,
        shopPhone: String,
        shopTaxNumber: String?,
        shopBankName: String?,
        shopBankBic: String?,
        shopBankIban: String?,
        shopEmail: String?,
        shopTimezone: String,
        shopWebsite: String?,
        restaurantMode: Boolean,
        kioskMode: Boolean,
        logoUrl: String?,
        createAt: kotlinx.datetime.LocalDateTime,
    ) = ShopInfoRecord(
        shopId = shopId,
        shopName = shopName,
        companyName = companyName,
        shopAddress = shopAddress,
        shopCity = shopCity,
        zipCode = zipCode.toInt(),
        ustIdNr = ustIdNr,
        shopCountry = shopCountry,
        shopPhone = shopPhone,
        shopTaxNumber = shopTaxNumber,
        shopBankName = shopBankName,
        shopBankBic = shopBankBic,
        shopBankIBAN = shopBankIban,
        shopEmail = shopEmail,
        shopTimezone = shopTimezone,
        shopWebsite = shopWebsite,
        restaurantMode = restaurantMode,
        kioskMode = kioskMode,
        logoUrl = logoUrl,
        createAt = createAt,
    )
}
