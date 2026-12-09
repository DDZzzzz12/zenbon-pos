package org.example.project.database.boot

/**
 * The one operator-facing message of the boot refusal (a database with tables, no Flyway history and a schema that
 * differs from the baseline).
 *
 * Wording approved by the user 2026-11-22. Placeholders: `{count}`
 * (number of differences) and `{differences}` (the first [SHOWN] of them, one per line, each as `kind: object (detail)`).
 */
object SchemaRefusalMessage {
    const val TEMPLATE_DE: String =
        "Der Server wurde nicht gestartet. Die Datenbank enthält Tabellen, aber keinen Flyway-Versionsverlauf " +
            "(flyway_schema_history), und ihr Aufbau weicht vom erwarteten Stand ab ({count} Abweichung(en)):\n" +
            "{differences}\n" +
            "Der Server verändert eine solche Datenbank nicht. Bitte die Datenbank aus einer Sicherung " +
            "wiederherstellen (oder eine leere Datenbank verwenden) und den Server danach neu starten."

    /** How many differences the message lists; the log names all of them. */
    const val SHOWN: Int = 10

    /** [TEMPLATE_DE] with [differences] filled in. */
    fun render(differences: List<String>): String {
        val shown = differences.take(SHOWN).joinToString("\n") { "  - $it" }
        val more = differences.size - SHOWN
        val list = if (more > 0) "$shown\n  ... und $more weitere" else shown
        return TEMPLATE_DE.replace("{count}", differences.size.toString()).replace("{differences}", list)
    }
}
