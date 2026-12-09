package org.example.project.features.setup.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.backup.BackupRestoreDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.enums.backup.BackupCopyStatus
import org.example.project.core.domain.enums.setup.StartPageTarget
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.scheduler.data.service.BuiltInJobsSeeder
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.service.ConfigurationService
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.AuditEntityRef

/**
 * Thin facade over [IShopConfigurationManager] / [ConfigurationRepository] that
 * exposes the read/write paths needed by the scheduler executors and (later)
 * the configuration routes. This implementation duplicates the persistence
 * shape that lives inline in `ConfigurationRoutes.kt` — those routes will be
 * refactored to delegate here in a follow-up task.
 */
class ConfigurationServiceImpl(
    private val configManager: IShopConfigurationManager,
    private val configRepository: ConfigurationRepository,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
    // Lazy provider — breaks the Koin constructor cycle
    // (ConfigurationServiceImpl <- BuiltInJobsSeeder <- ConfigurationService).
    private val seederProvider: () -> BuiltInJobsSeeder,
) : ConfigurationService {
    override suspend fun getDatevXmlConfig(shopId: Long): ShopConfigurationDto.DatevXmlConfigResponseDto =
        ShopConfigurationDto.DatevXmlConfigResponseDto(
            shopId = shopId,
            kassenName = ShopConfigurationManager.getDatevXmlKassenName(),
            exportPath = ShopConfigurationManager.getDatevXmlExportPath(),
            consultantNumber = ShopConfigurationManager.getDatevXmlConsultantNumber() ?: "",
            clientNumber = ShopConfigurationManager.getDatevXmlClientNumber() ?: "",
            sammeldebitor = ShopConfigurationManager.getDatevArSammeldebitor() ?: "",
            apExportMode = ShopConfigurationManager.getDatevApExportMode(),
            wirtschaftsjahrBeginn = ShopConfigurationManager.getDatevWirtschaftsjahrBeginn().toString(),
            sachkontenlaenge = ShopConfigurationManager.getDatevSachkontenlaenge(),
            festschreibung = ShopConfigurationManager.getDatevFestschreibung(),
            enabled = ShopConfigurationManager.getDatevAutoEnabled(),
            kassenbuchCadence = ShopConfigurationManager.getDatevKassenbuchCadence(),
            apLedgerCadence = ShopConfigurationManager.getDatevApLedgerCadence(),
            buchungsstapelCadence = ShopConfigurationManager.getDatevBuchungsstapelCadence(),
            runHour = ShopConfigurationManager.getDatevRunHour(),
        )

    override suspend fun updateDatevXmlConfig(
        shopId: Long,
        request: ShopConfigurationDto.UpdateDatevXmlConfigRequestDto,
    ): ShopConfigurationDto.DatevXmlConfigResponseDto {
        request.validate()

        // Mirror the JSON shape produced by ConfigurationRoutes.kt PUT /datev-xml — serialized,
        // never interpolated, because most of these fields are operator free text and a quote in
        // any of them would break out of the JSON string literal.
        val configJson =
            Json.encodeToString(
                ShopConfigurationDto.DatevXmlConfig.serializer(),
                ShopConfigurationDto.DatevXmlConfig(
                    enabled = request.enabled,
                    kassenName = request.kassenName,
                    exportPath = request.exportPath,
                    consultantNumber = request.consultantNumber,
                    clientNumber = request.clientNumber,
                    apExportMode = request.apExportMode,
                    wirtschaftsjahrBeginn = request.wirtschaftsjahrBeginn,
                    sachkontenlaenge = request.sachkontenlaenge,
                    festschreibung = request.festschreibung,
                    kassenbuchCadence = request.kassenbuchCadence,
                    apLedgerCadence = request.apLedgerCadence,
                    buchungsstapelCadence = request.buchungsstapelCadence,
                    runHour = request.runHour,
                ),
            )

        tx.run(write = true) {
            configRepository.setSetting(
                shopId = shopId,
                configKey = ConfigKey.DATEV_XML_CONFIG,
                value = configJson,
                description = "DATEV XML Schnittstelle configuration",
            )
            // Sammeldebitor is a separate flat setting (read by the AR export via
            // getDatevArSammeldebitor), not part of the DATEV_XML_CONFIG blob. Blank = unconfigured.
            configRepository.setSetting(
                shopId = shopId,
                configKey = ConfigKey.DATEV_AR_SAMMELDEBITOR,
                value = request.sammeldebitor.trim(),
                description = "DATEV Debitoren-Sammeldebitor (Personenkonto)",
            )
        }
        configManager.refreshConfiguration()
        seederProvider().seedDatev()

        return ShopConfigurationDto.DatevXmlConfigResponseDto(
            shopId = shopId,
            kassenName = request.kassenName,
            exportPath = request.exportPath,
            consultantNumber = request.consultantNumber,
            clientNumber = request.clientNumber,
            sammeldebitor = request.sammeldebitor.trim(),
            apExportMode = request.apExportMode,
            wirtschaftsjahrBeginn = request.wirtschaftsjahrBeginn,
            sachkontenlaenge = request.sachkontenlaenge,
            festschreibung = request.festschreibung,
            enabled = request.enabled,
            kassenbuchCadence = request.kassenbuchCadence,
            apLedgerCadence = request.apLedgerCadence,
            buchungsstapelCadence = request.buchungsstapelCadence,
            runHour = request.runHour,
        )
    }

    override suspend fun getBrowserStations(shopId: Long): JsonElement? = tx.run { configRepository.getSetting(shopId, ConfigKey.BROWSER_STATIONS.key) }

    override suspend fun updateBrowserStations(
        shopId: Long,
        employeeId: String,
        roles: Set<TerminalRole>,
    ) {
        val rolesJson =
            buildJsonObject {
                put("roles", buildJsonArray { roles.forEach { add(JsonPrimitive(it.name)) } })
            }
        auditor.audited(
            AuditSpec<Unit>(
                context = "updateBrowserStations(shopId=$shopId)",
                employeeId = employeeId,
                operation = "UPDATE_BROWSER_STATIONS",
                entityType = "SHOP_CONFIGURATION",
                auditEntity = { AuditEntityRef(id = shopId.toString(), name = "browser_stations") },
                auditState = { rolesJson.toString() },
            ),
        ) {
            tx.run(write = true) {
                configRepository.setSetting(
                    shopId = shopId,
                    configKey = ConfigKey.BROWSER_STATIONS,
                    value = rolesJson,
                    description = ConfigKey.BROWSER_STATIONS.description,
                )
            }
            // A failed refresh leaves the enforcement cache on the OLD roles while the
            // stored setting is already new: do not report success for that.
            if (!configManager.refreshConfiguration()) {
                throw PosException(
                    PosErrorCode.SERVICE_UNAVAILABLE,
                    HttpStatusCode.ServiceUnavailable,
                    "Browser-station setting saved, but the configuration cache could not be refreshed; retry",
                )
            }
        }
    }

    override suspend fun updateWebAccess(
        shopId: Long,
        employeeId: String,
        apiDocsEnabled: Boolean,
        startPageDefault: StartPageTarget,
    ) {
        val stateJson =
            buildJsonObject {
                put("apiDocsEnabled", JsonPrimitive(apiDocsEnabled))
                put("startPageDefault", JsonPrimitive(startPageDefault.wire))
            }
        auditor.audited(
            AuditSpec<Unit>(
                context = "updateWebAccess(shopId=$shopId)",
                employeeId = employeeId,
                operation = "UPDATE_WEB_ACCESS",
                entityType = "SHOP_CONFIGURATION",
                auditEntity = { AuditEntityRef(id = shopId.toString(), name = "web_access") },
                auditState = { stateJson.toString() },
            ),
        ) {
            tx.run(write = true) {
                configRepository.setSetting(
                    shopId = shopId,
                    configKey = ConfigKey.API_DOCS_ENABLED,
                    value = JsonPrimitive(apiDocsEnabled),
                    description = ConfigKey.API_DOCS_ENABLED.description,
                )
                configRepository.setSetting(
                    shopId = shopId,
                    configKey = ConfigKey.START_PAGE_DEFAULT,
                    value = JsonPrimitive(startPageDefault.wire),
                    description = ConfigKey.START_PAGE_DEFAULT.description,
                )
            }
            // Same rule as browser stations: a stale cache would keep serving the old state.
            if (!configManager.refreshConfiguration()) {
                throw PosException(
                    PosErrorCode.SERVICE_UNAVAILABLE,
                    HttpStatusCode.ServiceUnavailable,
                    "Web-access settings saved, but the configuration cache could not be refreshed; retry",
                )
            }
        }
    }

    override suspend fun getBackupConfig(shopId: Long): BackupRestoreDto.BackupConfigDto =
        BackupRestoreDto.BackupConfigDto(
            defaultBackupPath = configManager.getDefaultBackupPath(),
            lastBackupAt = configManager.getLastBackupAt(),
            autoEnabled = configManager.getBackupAutoEnabled(),
            cadence = configManager.getBackupCadence(),
            retentionCount = configManager.getBackupRetentionCount(),
            runHour = configManager.getBackupRunHour(),
            maxUploadBytes = configManager.getBackupMaxUploadBytes(),
            copyTo = configManager.getBackupCopyTarget(),
            copyRetentionCount = configManager.getBackupCopyRetentionCount(),
            lastCopyAt = configManager.getLastBackupCopyAt(),
            lastCopyStatus = configManager.getLastBackupCopyStatus(),
            lastCopyError = configManager.getLastBackupCopyError(),
        )

    override suspend fun touchLastBackupAt(
        shopId: Long,
        at: String,
    ) {
        tx.run(write = true) {
            val existingJson = configRepository.getSetting(shopId, ConfigKey.BACKUP_CONFIG.key) as? JsonObject
            val updatedJson =
                buildJsonObject {
                    // Preserve every existing field, then overwrite lastBackupAt.
                    existingJson?.forEach { (k, v) -> put(k, v) }
                    put("lastBackupAt", at)
                }
            configRepository.setSetting(
                shopId = shopId,
                configKey = ConfigKey.BACKUP_CONFIG,
                value = Json.encodeToString(JsonObject.serializer(), updatedJson),
            )
        }
        configManager.refreshConfiguration()
    }

    override suspend fun recordBackupCopy(
        shopId: Long,
        at: String?,
        status: BackupCopyStatus,
        error: String?,
    ) {
        tx.run(write = true) {
            val existingJson = configRepository.getSetting(shopId, ConfigKey.BACKUP_CONFIG.key) as? JsonObject
            val updatedJson =
                buildJsonObject {
                    existingJson?.forEach { (k, v) -> put(k, v) }
                    // lastCopyAt keeps the last VERIFIED copy: only a success moves it.
                    if (at != null) put("lastCopyAt", at)
                    put("lastCopyStatus", status.name)
                    put("lastCopyError", error)
                }
            configRepository.setSetting(
                shopId = shopId,
                configKey = ConfigKey.BACKUP_CONFIG,
                value = Json.encodeToString(JsonObject.serializer(), updatedJson),
            )
        }
        configManager.refreshConfiguration()
    }
}
