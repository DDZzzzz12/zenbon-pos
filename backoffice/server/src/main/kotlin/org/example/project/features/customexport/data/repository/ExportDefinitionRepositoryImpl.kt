package org.example.project.features.customexport.data.repository

import org.example.project.backoffice.db.BackofficeDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.features.customexport.domain.models.ExportDefinitionFieldRecord
import org.example.project.features.customexport.domain.models.ExportDefinitionRecord
import org.example.project.features.customexport.domain.models.NewExportDefinition
import org.example.project.features.customexport.domain.repository.ExportDefinitionRepository
import org.example.project.utils.formatter.currentTimeStamp

/** [ExportDefinitionRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction. */
class ExportDefinitionRepositoryImpl(
    private val engine: DatabaseEngine,
) : ExportDefinitionRepository {
    private val queries = BackofficeDatabases.create(engine.driver).exportDefinitionQueries

    override fun listForShop(shopId: Long): List<ExportDefinitionRecord> {
        val fieldsByDefinition =
            queries
                .selectFieldsForShop(shopId) { definitionId, fieldKey, position, heading ->
                    definitionId to ExportDefinitionFieldRecord(fieldKey, position.toInt(), heading)
                }.executeAsList()
                .groupBy({ it.first }, { it.second })
        return queries.selectForShop(shopId, ::toRecordWithoutFields).executeAsList().map {
            it.copy(fields = fieldsByDefinition[it.id].orEmpty())
        }
    }

    override fun findById(id: Long): ExportDefinitionRecord? {
        val header = queries.selectById(id, ::toRecordWithoutFields).executeAsOneOrNull() ?: return null
        return header.copy(fields = fieldsOf(id))
    }

    override fun create(new: NewExportDefinition): ExportDefinitionRecord {
        queries.insertDefinition(
            shopId = new.shopId,
            name = new.name,
            subjectKey = new.subjectKey,
            createdByEmployeeId = new.createdByEmployeeId,
            dateFrom = new.dateFrom,
            dateTo = new.dateTo,
            enabledToggles = new.enabledToggles,
            createdAt = currentTimeStamp(),
        )
        // Read straight after the header insert: the field inserts below advance the id sequence.
        val id = engine.sql.lastInsertId()
        insertFields(id, new)
        return checkNotNull(findById(id)) { "Created export definition $id not found" }
    }

    override fun update(
        id: Long,
        change: NewExportDefinition,
    ): ExportDefinitionRecord? {
        if (queries.selectById(id).executeAsOneOrNull() == null) return null
        queries.updateDefinition(
            name = change.name,
            subjectKey = change.subjectKey,
            dateFrom = change.dateFrom,
            dateTo = change.dateTo,
            enabledToggles = change.enabledToggles,
            updatedAt = currentTimeStamp(),
            id = id,
        )
        queries.deleteFieldsOf(id)
        insertFields(id, change)
        return findById(id)
    }

    override fun delete(id: Long): Boolean {
        if (queries.selectById(id).executeAsOneOrNull() == null) return false
        // The fields go with it through the table's ON DELETE CASCADE.
        queries.deleteById(id)
        return true
    }

    private fun insertFields(
        definitionId: Long,
        definition: NewExportDefinition,
    ) {
        definition.fields.forEach { queries.insertField(definitionId, it.fieldKey, it.position.toLong(), it.heading) }
    }

    private fun fieldsOf(definitionId: Long): List<ExportDefinitionFieldRecord> =
        queries
            .selectFieldsOf(definitionId) { _, fieldKey, position, heading ->
                ExportDefinitionFieldRecord(fieldKey, position.toInt(), heading)
            }.executeAsList()

    @Suppress("LongParameterList")
    private fun toRecordWithoutFields(
        id: Long,
        shopId: Long,
        name: String,
        subjectKey: String,
        createdByEmployeeId: String?,
        dateFrom: kotlinx.datetime.LocalDateTime?,
        dateTo: kotlinx.datetime.LocalDateTime?,
        enabledToggles: String?,
        createdAt: kotlinx.datetime.LocalDateTime,
        updatedAt: kotlinx.datetime.LocalDateTime?,
    ) = ExportDefinitionRecord(
        id,
        shopId,
        name,
        subjectKey,
        createdByEmployeeId,
        dateFrom,
        dateTo,
        enabledToggles,
        createdAt,
        updatedAt,
        emptyList(),
    )
}
