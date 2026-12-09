package org.example.project.features.setup.domain.service

import kotlinx.serialization.json.JsonElement

/** The accounting settings the configuration routes store; owns their transactions. Values arrive serialized. */
interface AccountingConfigurationService {
    /** DATEV_XML_CONFIG and DATEV_AR_SAMMELDEBITOR, in one write transaction. */
    suspend fun saveDatevXmlConfig(
        shopId: Long,
        configJson: String,
        sammeldebitor: String,
    )

    suspend fun saveDatevAccountMapping(
        shopId: Long,
        mappingJson: String,
    )

    suspend fun documentStorageConfig(shopId: Long): JsonElement?

    suspend fun saveDocumentStorageConfig(
        shopId: Long,
        configJson: String,
    )
}
