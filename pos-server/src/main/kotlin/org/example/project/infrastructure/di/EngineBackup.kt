package org.example.project.infrastructure.di

import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.LiveDataSourceProvider
import org.example.project.db.DatabaseEngine
import org.example.project.db.EngineKind
import org.example.project.db.archive.BackupEngine
import org.example.project.db.sqlite.SqliteBackupEngine
import org.example.project.features.backup.data.service.ArchiveCatalogResource
import org.example.project.features.backup.data.service.PostgresBackupEngine

/**
 * The [BackupEngine] that belongs to [engine]: [SqliteBackupEngine] (same-version archives only) on SQLite, otherwise
 * [PostgresBackupEngine] over the live pool. [live] is only handed to the Postgres engine, which asks for the pool when
 * it runs, so a SQLite server (no pool) never touches it.
 */
internal fun engineBackup(
    engine: DatabaseEngine,
    live: LiveDataSourceProvider,
): BackupEngine =
    when (engine.kind) {
        EngineKind.SQLITE -> SqliteBackupEngine(engine, ArchiveCatalogResource.catalog, DatabaseSchemaVersion.CURRENT)
        else -> PostgresBackupEngine(live)
    }
