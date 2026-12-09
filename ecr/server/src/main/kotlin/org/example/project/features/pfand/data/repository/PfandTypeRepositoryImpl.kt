package org.example.project.features.pfand.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Pfand_type
import org.example.project.features.pfand.domain.models.PfandTypeChange
import org.example.project.features.pfand.domain.models.PfandTypeRecord
import org.example.project.features.pfand.domain.repository.PfandTypeRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [PfandTypeRepository] on any [DatabaseEngine] (SQLite or PostgreSQL):
 * one set of queries (`PfandType.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`/`updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class PfandTypeRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : PfandTypeRepository {
    private val queries = EcrDatabases.create(engine.driver).pfandTypeQueries

    override fun list(includeInactive: Boolean): List<PfandTypeRecord> {
        val rows = if (includeInactive) queries.selectAll() else queries.selectActive()
        return rows.executeAsList().map { it.toRecord() }
    }

    override fun findById(id: Long): PfandTypeRecord? = queries.selectById(id).executeAsOneOrNull()?.toRecord()

    override fun findActiveByName(name: String): PfandTypeRecord? =
        queries
            .selectActiveByName(name)
            .executeAsList()
            .firstOrNull()
            ?.toRecord()

    override fun create(
        name: String,
        depositValue: Decimal,
        vatClass: String,
    ): PfandTypeRecord {
        val stamp = now()
        queries.insert(name, depositValue, vatClass, stamp, stamp)
        return reread(engine.sql.lastInsertId())
    }

    override fun update(
        id: Long,
        change: PfandTypeChange,
    ): PfandTypeRecord? {
        if (findById(id) == null) return null
        queries.update(
            name = change.name,
            depositValue = change.depositValue,
            vatClass = change.vatClass,
            isActive = change.isActive,
            updatedAt = now(),
            id = id,
        )
        return reread(id)
    }

    override fun deactivate(id: Long): Boolean {
        if (findById(id) == null) return false
        queries.deactivate(updatedAt = now(), id = id)
        return true
    }

    private fun reread(id: Long): PfandTypeRecord = checkNotNull(findById(id)) { "Pfand type $id vanished after its write" }

    private fun Pfand_type.toRecord() =
        PfandTypeRecord(
            id = id,
            name = name,
            depositValue = deposit_value,
            vatClass = vat_class,
            isActive = is_active,
            createdAt = created_at,
            updatedAt = updated_at,
        )
}
