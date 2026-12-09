package org.example.project.features.setup.data.service

import kotlinx.serialization.json.JsonElement
import org.example.project.db.Transactor
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.service.AccountingConfigurationService

/** See [AccountingConfigurationService]. */
class AccountingConfigurationServiceImpl(
    private val configRepository: ConfigurationRepository,
    private val tx: Transactor,
) : AccountingConfigurationService {
    override suspend fun saveDatevXmlConfig(
        shopId: Long,
        configJson: String,
        sammeldebitor: String,
    ) {
        tx.run(write = true) {
            configRepository.setSetting(
                shopId = shopId,
                configKey = ConfigKey.DATEV_XML_CONFIG,
                value = configJson,
                description = "DATEV XML Schnittstelle configuration",
            )
            // Sammeldebitor lives in its own flat setting (read by the AR export via
            // getDatevArSammeldebitor), not inside the DATEV_XML_CONFIG blob. Blank = unconfigured.
            configRepository.setSetting(
                shopId = shopId,
                configKey = ConfigKey.DATEV_AR_SAMMELDEBITOR,
                value = sammeldebitor,
                description = "DATEV Debitoren-Sammeldebitor (Personenkonto)",
            )
        }
    }

    override suspend fun saveDatevAccountMapping(
        shopId: Long,
        mappingJson: String,
    ) {
        tx.run(write = true) {
            configRepository.setSetting(
                shopId = shopId,
                configKey = ConfigKey.DATEV_ACCOUNT_MAPPING,
                value = mappingJson,
                description = "DATEV account mapping (Kassenbuch line kinds)",
            )
        }
    }

    override suspend fun documentStorageConfig(shopId: Long): JsonElement? =
        tx.run { configRepository.getSetting(shopId, ConfigKey.DOCUMENT_STORAGE_CONFIG.key) }

    override suspend fun saveDocumentStorageConfig(
        shopId: Long,
        configJson: String,
    ) {
        tx.run(write = true) {
            configRepository.setSetting(
                shopId = shopId,
                configKey = ConfigKey.DOCUMENT_STORAGE_CONFIG,
                value = configJson,
                description = "Document storage configuration: storage path, upload limits, and additional document types",
            )
        }
    }
}
