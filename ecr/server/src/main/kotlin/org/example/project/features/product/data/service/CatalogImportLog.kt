package org.example.project.features.product.data.service

import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData

/** The one `bulk-import` entry-log row a catalog CSV import writes, shared by the category, product and extras imports. */
object CatalogImportLog {
    const val BULK_ENTITY_ID = "bulk-import"

    /**
     * @param nameNoun the noun in the row's name (`CSV Import: 3 <nameNoun> imported`)
     * @param messageNoun the noun in the row's message (`Bulk imported 3 <messageNoun> from CSV (…)`)
     */
    fun config(
        type: ChangeEntityType,
        nameNoun: String,
        messageNoun: String,
    ): EntryLogConfig<InitialSetupDto.CsvImportResultDto> =
        EntryLogConfig(
            logType = type,
            logOperation = LogOperation.CREATE,
            extractLogData = { result ->
                EntryLogData(
                    BULK_ENTITY_ID,
                    "CSV Import: ${result.successCount} $nameNoun imported",
                    "Bulk imported ${result.successCount} $messageNoun from CSV (${result.errorCount} failed)",
                )
            },
        )
}
