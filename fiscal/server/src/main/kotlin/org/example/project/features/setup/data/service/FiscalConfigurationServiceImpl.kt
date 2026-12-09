package org.example.project.features.setup.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.error.PosErrorCode
import org.example.project.core.utils.KassenbuchBelegDateRule
import org.example.project.db.Transactor
import org.example.project.features.kassenbuch.domain.service.CashBookService
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.setup.domain.service.FiscalConfigurationService
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.BsiCertificationId
import org.slf4j.LoggerFactory

/**
 * [FiscalConfigurationService] on [Transactor]: each setting is one write transaction, the shop
 * configuration cache is refreshed after its commit, and the Kassenmeldung asks the TSE before its read
 * transaction and builds the record after it.
 */
class FiscalConfigurationServiceImpl(
    private val config: ConfigurationRepository,
    private val shops: ShopInfoRepository,
    private val books: CashBookService,
    private val configManager: IShopConfigurationManager,
    private val tseAdmin: TseAdminProvider,
    private val tx: Transactor,
) : FiscalConfigurationService {
    private val logger = LoggerFactory.getLogger(FiscalConfigurationServiceImpl::class.java)

    override suspend fun setCashBookTransferTarget(
        shopId: Long,
        targetId: Long?,
    ) {
        if (targetId != null) requireTransferTarget(targetId)
        // Stored as the plain id, or "" for off — the shape ShopConfigurationManager
        // .getCashBookTransferTargetId() already reads on the Z-Bon closing path.
        tx.run(write = true) {
            config.setSetting(
                shopId = shopId,
                configKey = ConfigKey.CASH_BOOK_TRANSFER_TARGET,
                value = targetId?.toString() ?: "",
                description = "Cash book receiving the daily takings on Z-Bon (Geldtransit)",
            )
        }
        configManager.refreshConfiguration()
        logger.info("Cash-book transfer target for shopId $shopId set to ${targetId ?: "off"}")
    }

    override suspend fun setKassenbuchBelegAge(
        shopId: Long,
        maxAgeDays: Int,
    ) {
        if (maxAgeDays !in KassenbuchBelegDateRule.ALLOWED_MAX_AGE_DAYS) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.UnprocessableEntity,
                "maxAgeDays must be between ${KassenbuchBelegDateRule.ALLOWED_MAX_AGE_DAYS.first} and " +
                    "${KassenbuchBelegDateRule.ALLOWED_MAX_AGE_DAYS.last}, got $maxAgeDays",
            )
        }
        tx.run(write = true) {
            config.setSetting(
                shopId = shopId,
                configKey = ConfigKey.KASSENBUCH_MAX_BELEG_AGE_DAYS,
                value = maxAgeDays.toString(),
                description = "Maximum age in days of a Kassenbuch entry's Beleg date",
            )
        }
        configManager.refreshConfiguration()
        logger.info("Kassenbuch Beleg age limit for shopId $shopId set to $maxAgeDays days")
    }

    override suspend fun kassenMeldung(shopId: Long): ShopConfigurationDto.KassenMeldungResponseDto {
        // The TSE call is device IO: it runs before, never inside, the read transaction.
        val tseInfo = liveTseInfo()
        val (shop, kassenConfigJson, tseConfigJson) =
            tx.run {
                Triple(
                    shops.findById(shopId) ?: throw NoSuchElementException("Shop not found for id: $shopId"),
                    config.getSettingAsString(shopId, ConfigKey.KASSEN_MELDUNG_CONFIG.key),
                    config.getSetting(shopId, ConfigKey.TSE_CONFIG.key),
                )
            }
        return toResponse(shop, parseKassenConfig(shopId, kassenConfigJson), tseConfigJson, tseInfo)
    }

    /**
     * Refuses [targetId] when it names no listed book (404) or the fiscal Ladenkasse (422). `list()` lists
     * active books only, so a deactivated book is not found and answers 404; the deactivated check below is
     * a backstop that cannot fire while that holds (ruling R6-Q11 keeps the 404).
     */
    private suspend fun requireTransferTarget(targetId: Long) {
        val target =
            books.list().firstOrNull { it.id == targetId }
                ?: throw PosException(
                    PosErrorCode.RESOURCE_NOT_FOUND,
                    HttpStatusCode.NotFound,
                    "Cash book with id=$targetId not found",
                )
        if (target.isFiscal) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.UnprocessableEntity,
                "'${target.name}' is the fiscal Ladenkasse and cannot be its own transfer target",
            )
        }
        if (!target.isActive) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.UnprocessableEntity,
                "'${target.name}' is deactivated and cannot receive the daily takings",
            )
        }
    }

    /** The live TSE data, or null when the TSE cannot be reached; the Kassenmeldung then falls back to the config. */
    private suspend fun liveTseInfo(): TseDto.TseInfoDto? =
        try {
            tseAdmin.getInfo()
        } catch (e: PosException) {
            logger.warn("Failed to get TSE info for Kassenmeldung: code=${e.code} msg=${e.message}", e)
            null
        } catch (e: Exception) {
            logger.warn("TSE not available for Kassenmeldung", e)
            null
        }

    /** The record from the stored shop and settings and the live TSE data; no database access. */
    private fun toResponse(
        shop: ShopInfoRecord,
        kassenConfig: ShopConfigurationDto.KassenMeldungConfigDto,
        tseConfigJson: JsonElement?,
        tseInfo: TseDto.TseInfoDto?,
    ): ShopConfigurationDto.KassenMeldungResponseDto {
        val bsiCertIdOverride = tseConfigJson?.stringField("bsiCertIdOverride")
        // Live TSE data if available, else the config-based description.
        val tseDescription = tseInfo?.tseDescription ?: tseConfigJson?.stringField("tseDescription")
        val bsiCertId = bsiCertIdOverride ?: BsiCertificationId.fromTseDescription(tseDescription)
        return ShopConfigurationDto.KassenMeldungResponseDto(
            betriebsstaetteName = shop.shopName,
            betriebsstaetteStreet = shop.shopAddress,
            betriebsstaetteZip = shop.zipCode.toString(),
            betriebsstaetteCity = shop.shopCity,
            betriebsstaetteCountry = shop.shopCountry,
            kasseSeriennr = kassenConfig.kasseSeriennr,
            kasseBrand = kassenConfig.kasseBrand,
            kasseModell = kassenConfig.kasseModell,
            kasseSwBrand = kassenConfig.kasseSwBrand,
            kasseSwVersion = kassenConfig.kasseSwVersion,
            artDesAufzeichnungssystems = kassenConfig.artDesAufzeichnungssystems,
            inbetriebnahme = kassenConfig.inbetriebnahme,
            tseSerialNumberHex = tseInfo?.tseSerialNumberHex,
            tseDescription = tseDescription,
            tseCertificateExpirationDate = tseInfo?.certificateExpirationDate,
            tseFormFactor = mapFormFactor(tseInfo?.formFactor),
            tseBsiCertId = bsiCertId,
        )
    }

    private fun parseKassenConfig(
        shopId: Long,
        json: String?,
    ): ShopConfigurationDto.KassenMeldungConfigDto =
        json?.let {
            try {
                Json.decodeFromString<ShopConfigurationDto.KassenMeldungConfigDto>(it)
            } catch (e: Exception) {
                logger.warn("Failed to parse KASSEN_MELDUNG_CONFIG for shopId: $shopId, using defaults", e)
                ShopConfigurationDto.KassenMeldungConfigDto()
            }
        } ?: ShopConfigurationDto.KassenMeldungConfigDto()

    /** The string value of [name] in this JSON object; null when absent, not a primitive, or not an object. */
    private fun JsonElement.stringField(name: String): String? =
        try {
            jsonObject[name]?.jsonPrimitive?.contentOrNull
        } catch (e: Exception) {
            null
        }

    /** Map TSE formFactor to ELSTER Bauform */
    private fun mapFormFactor(formFactor: String?): String? =
        when {
            formFactor == null -> null
            formFactor.contains("uSD", ignoreCase = true) || formFactor.contains("SD", ignoreCase = true) -> "SD-Karte"
            formFactor.contains("USB", ignoreCase = true) -> "USB-Stick"
            formFactor.contains("Cloud", ignoreCase = true) -> "Cloud"
            else -> "keine Angabe"
        }
}
