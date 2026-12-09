package org.example.project.features.backup

import kotlinx.coroutines.runBlocking
import org.example.project.db.EngineKind
import org.example.project.db.archive.ArchiveManifest
import org.example.project.db.archive.ArchiveSink
import org.example.project.db.archive.ArchiveSource
import org.example.project.db.archive.BackupEngine
import org.example.project.db.archive.RestoreSteps
import org.example.project.features.backup.data.service.BusinessDataProbe
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BusinessDataProbeTest {
    private fun engine(withRows: Set<String>) =
        object : BackupEngine {
            override val kind = EngineKind.SQLITE

            override suspend fun productVersion() = "test"

            override suspend fun schemaVersion() = 1

            override suspend fun hasRows(table: String) = table in withRows

            override suspend fun write(sink: ArchiveSink): ArchiveManifest = error("not used")

            override suspend fun checkRestorable(source: ArchiveSource) = error("not used")

            override suspend fun restore(
                source: ArchiveSource,
                steps: RestoreSteps,
            ) = error("not used")
        }

    @Test
    fun `a database without business rows has no data`() {
        assertNull(runBlocking { BusinessDataProbe.firstTableWithData(engine(setOf("location_types", "cash_book", "employees"))) })
    }

    @Test
    fun `a Kassenbuch row alone counts although there is no order`() {
        assertEquals("kassenbuch_header", runBlocking { BusinessDataProbe.firstTableWithData(engine(setOf("kassenbuch_header"))) })
    }

    @Test
    fun `each listed table counts on its own`() {
        BusinessDataProbe.TABLES.forEach { table ->
            assertEquals(table, runBlocking { BusinessDataProbe.firstTableWithData(engine(setOf(table))) })
        }
    }
}
