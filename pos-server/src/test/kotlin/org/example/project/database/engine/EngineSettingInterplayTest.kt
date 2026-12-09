package org.example.project.database.engine

import io.ktor.server.config.MapApplicationConfig
import org.example.project.database.DatabaseBootConfig
import org.example.project.database.DatabaseEngineSetting
import org.example.project.testutils.SourceRoots
import org.example.project.utils.config.AppConfig
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The engine setting and its surroundings (step 4 T9): `database.engine` picks the server's boot engine, the
 * `pos.test.engine` system property picks the test database of the golden leg, and neither reads the other. Also pins
 * that the operator templates and the manual name the setting and its refusals.
 */
class EngineSettingInterplayTest {
    private val testProperty = "pos.test.engine"

    private fun config(engine: String? = null) =
        AppConfig(MapApplicationConfig(*listOfNotNull("database.mode" to "embedded", engine?.let { "database.engine" to it }).toTypedArray()))

    private fun withTestProperty(
        value: String,
        block: () -> Unit,
    ) {
        val before = System.getProperty(testProperty)
        System.setProperty(testProperty, value)
        try {
            block()
        } finally {
            if (before == null) System.clearProperty(testProperty) else System.setProperty(testProperty, before)
        }
    }

    @Test
    fun mainNeverReadsTestEngineProperty() {
        val files = SourceRoots.kotlinFiles(SourceRoots.allModuleMainRoots())
        assertTrue(files.size > 500, "scanned only ${files.size} files — the guard would pass vacuously")
        val offenders = files.filter { testProperty in it.readText() }.map { it.name }
        assertEquals(emptyList(), offenders, "main code must not mention $testProperty; it selects the test database only")
    }

    @Test
    fun bootEngineIgnoresTestProperty() {
        withTestProperty("sqlite") {
            assertTrue(DatabaseEngineSetting.resolve(config(), emptyMap()) is DatabaseBootConfig.Postgres)
        }
        withTestProperty("postgres") {
            assertTrue(DatabaseEngineSetting.resolve(config(engine = "sqlite"), emptyMap()) is DatabaseBootConfig.Sqlite)
        }
    }

    @Test
    fun envExampleMentionsSetting() {
        val text = File(SourceRoots.repoRoot, "pos-server/.env.example").readText()
        assertTrue("DATABASE_ENGINE" in text)
        assertTrue("test/demo" in text)
    }

    @Test
    fun manualMentionsRefusals() {
        val text = File(SourceRoots.repoRoot, "pos-server/src/main/resources/manual/kap-16-fehlerbehebung.html").readText()
        assertTrue("Der Server wurde nicht gestartet. Die Einstellung DATABASE_ENGINE hat den Wert" in text)
        assertTrue("hat die Datenbankversion" in text)
        assertTrue("Die Kopie vor der Aktualisierung der SQLite-Datei" in text, "S16 row missing in kap-16")
        assertTrue("im PostgreSQL-Datenverzeichnis" in text, "S14 row missing in kap-16")
        assertTrue("ist leer oder fehlt, w&auml;hrend die SQLite-Datei" in text, "S15 row missing in kap-16")
    }
}
