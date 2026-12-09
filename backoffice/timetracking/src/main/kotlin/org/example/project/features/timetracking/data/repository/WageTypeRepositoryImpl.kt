package org.example.project.features.timetracking.data.repository

import org.example.project.backoffice.db.BackofficeDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.features.timetracking.domain.models.WageTypeRecord
import org.example.project.features.timetracking.domain.repository.WageTypeRepository
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [WageTypeRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 */
class WageTypeRepositoryImpl(
    engine: DatabaseEngine,
) : WageTypeRepository {
    private val queries = BackofficeDatabases.create(engine.driver).wageTypeQueries

    override fun findAll(): List<WageTypeRecord> = queries.selectAll(::toRecord).executeAsList()

    override fun findById(id: UUID): WageTypeRecord? = queries.selectById(id.toKotlinUuid(), ::toRecord).executeAsOneOrNull()

    override fun findByCode(code: Int): WageTypeRecord? = queries.selectByCode(code.toLong(), ::toRecord).executeAsOneOrNull()

    override fun findDefault(): WageTypeRecord? = queries.selectDefault(::toRecord).executeAsOneOrNull()

    override fun create(
        code: Int,
        name: String,
        description: String?,
        isDefault: Boolean,
    ): WageTypeRecord {
        val id = UUID.randomUUID()
        queries.insert(id.toKotlinUuid(), code.toLong(), name, description, isDefault)
        return WageTypeRecord(id, code, name, description, isDefault)
    }

    override fun update(
        id: UUID,
        code: Int?,
        name: String?,
        description: String?,
        isDefault: Boolean?,
    ): WageTypeRecord? {
        if (findById(id) == null) return null
        queries.update(code?.toLong(), name, description, isDefault, id.toKotlinUuid())
        return findById(id)
    }

    override fun delete(id: UUID): Boolean {
        if (findById(id) == null) return false
        queries.deleteById(id.toKotlinUuid())
        return true
    }

    private fun toRecord(
        id: Uuid,
        code: Long,
        name: String,
        description: String?,
        isDefault: Boolean,
    ) = WageTypeRecord(id.toJavaUuid(), code.toInt(), name, description, isDefault)
}
