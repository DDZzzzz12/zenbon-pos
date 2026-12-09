package org.example.project.features.timetracking.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.features.timetracking.domain.models.CostCenterRecord
import org.example.project.features.timetracking.domain.repository.CostCenterRepository
import org.example.project.platform.db.PlatformDatabases
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [CostCenterRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction: the
 * service owns the boundary.
 */
@OptIn(ExperimentalUuidApi::class)
class CostCenterRepositoryImpl(
    engine: DatabaseEngine,
) : CostCenterRepository {
    private val queries = PlatformDatabases.create(engine.driver).costCenterQueries

    override fun findAll(includeInactive: Boolean): List<CostCenterRecord> =
        if (includeInactive) {
            queries.selectAll(::toRecord).executeAsList()
        } else {
            queries.selectActive(::toRecord).executeAsList()
        }

    override fun findById(id: UUID): CostCenterRecord? = queries.selectById(id.toKotlinUuid(), ::toRecord).executeAsOneOrNull()

    override fun findByCode(code: String): CostCenterRecord? = queries.selectByCode(code, ::toRecord).executeAsOneOrNull()

    override fun create(
        code: String,
        name: String,
        isActive: Boolean,
    ): CostCenterRecord {
        val id = UUID.randomUUID()
        queries.insert(id.toKotlinUuid(), code, name, isActive)
        return checkNotNull(findById(id)) { "cost_center $id vanished after insert" }
    }

    override fun update(
        id: UUID,
        code: String?,
        name: String?,
        isActive: Boolean?,
    ): CostCenterRecord? {
        val current = findById(id) ?: return null
        queries.updateById(code ?: current.code, name ?: current.name, isActive ?: current.isActive, id.toKotlinUuid())
        return findById(id)
    }

    override fun delete(id: UUID): Boolean {
        if (findById(id) == null) return false
        queries.deleteById(id.toKotlinUuid())
        return true
    }

    private fun toRecord(
        id: Uuid,
        code: String,
        name: String,
        isActive: Boolean,
    ) = CostCenterRecord(id.toJavaUuid(), code, name, isActive)
}
