package org.example.project.database

/**
 * The operator-facing texts of the engine setting and of an unusable SQLite file (German, like `SchemaRefusalMessage`).
 *
 * Wording from the step 4 plan, user-visible strings S1 to S5 and S11 to S16; placeholders `{value}`, `{path}`, `{reason}`, `{found}`,
 * `{expected}`, `{sqlite}` and `{postgres}`.
 */
object SqliteRefusalMessage {
    const val UNKNOWN_ENGINE_DE: String =
        "Der Server wurde nicht gestartet. Die Einstellung DATABASE_ENGINE hat den Wert „{value}“. " +
            "Erlaubt sind „postgres“ (Standard) und „sqlite“ (nur für Test und Demo). " +
            "Bitte den Wert korrigieren oder die Einstellung entfernen und den Server neu starten."

    const val EXTERNAL_MODE_DE: String =
        "Der Server wurde nicht gestartet. DATABASE_ENGINE=sqlite und DATABASE_MODE=external passen nicht zusammen: " +
            "SQLite ist eine Datei auf diesem Rechner und braucht keinen Datenbankserver. " +
            "Bitte DATABASE_MODE entfernen oder DATABASE_ENGINE=postgres setzen."

    const val UNUSABLE_DE: String =
        "Der Server wurde nicht gestartet. Die SQLite-Datei „{path}“ kann nicht angelegt oder geöffnet werden ({reason}). " +
            "Bitte Pfad (SQLITE_PATH) und Schreibrechte prüfen und den Server neu starten."

    const val TOO_OLD_DE: String =
        "Der Server wurde nicht gestartet. Die SQLite-Datei „{path}“ hat die Datenbankversion {found}; " +
            "die älteste Version, die dieser Server aktualisieren kann, ist {baseline}. Die Datei bleibt unverändert. " +
            "Bitte mit einer neuen, leeren Datei starten und eine Sicherung wiederherstellen, oder PostgreSQL verwenden."

    const val TOO_NEW_DE: String =
        "Der Server wurde nicht gestartet. Die SQLite-Datei „{path}“ hat die Datenbankversion {found}, " +
            "dieser Server kennt nur bis {expected}. Die Datei stammt aus einer neueren Programmversion und bleibt unverändert. " +
            "Bitte die passende, neuere Programmversion verwenden. Soll stattdessen die ältere Programmversion weiterlaufen: " +
            "Vor der Aktualisierung wurde neben der Datei eine Kopie des früheren Zustands angelegt („{path}.pre-v<Version>“). " +
            "Den Server beenden, diese Kopie an die Stelle der Datei legen und dann die ältere Programmversion starten."

    const val UPGRADE_FAILED_DE: String =
        "Der Server wurde nicht gestartet. Die Aktualisierung der SQLite-Datei „{path}“ von Version {from} auf {to} " +
            "ist fehlgeschlagen ({reason}). Die Datei wurde nicht verändert; eine Kopie des Zustands vor der Aktualisierung " +
            "liegt unter „{copy}“. Bitte den Support kontaktieren."

    const val UPGRADE_COPY_FAILED_DE: String =
        "Der Server wurde nicht gestartet. Die Kopie vor der Aktualisierung der SQLite-Datei „{path}“ konnte nicht " +
            "angelegt werden ({reason}). Die Datei wurde nicht verändert. " +
            "Bitte Speicherplatz freigeben oder die Schreibrechte des Ordners prüfen und den Server neu starten."

    const val SQLITE_BESIDE_POSTGRES_DATA_DE: String =
        "Der Server wurde nicht gestartet. Als Datenbank ist SQLite eingestellt (DATABASE_ENGINE=sqlite), aber die " +
            "SQLite-Datei „{sqlite}“ ist leer oder fehlt, während im PostgreSQL-Datenverzeichnis „{postgres}“ bereits Daten liegen. " +
            "Der Server hätte mit einer leeren Datenbank gestartet. Es wurde nichts verändert. " +
            "Bitte DATABASE_ENGINE wieder auf postgres stellen (oder die Einstellung entfernen). " +
            "Soll tatsächlich auf SQLite gewechselt werden, das PostgreSQL-Datenverzeichnis zuvor bewusst sichern und verschieben oder entfernen."

    const val POSTGRES_BESIDE_SQLITE_DATA_DE: String =
        "Der Server wurde nicht gestartet. Als Datenbank ist PostgreSQL eingestellt (DATABASE_ENGINE=postgres), aber das " +
            "PostgreSQL-Datenverzeichnis „{postgres}“ ist leer oder fehlt, während die SQLite-Datei „{sqlite}“ bereits Daten enthält. " +
            "Der Server hätte mit einer leeren Datenbank gestartet. Es wurde nichts verändert. " +
            "Bitte DATABASE_ENGINE wieder auf sqlite stellen. " +
            "Soll tatsächlich auf PostgreSQL gewechselt werden, die SQLite-Datei zuvor bewusst sichern und verschieben oder entfernen."

    const val UPGRADED_LOG: String =
        "SQLite database {path} upgraded from version {from} to {to}; copy of the previous state: {copy}"

    const val FOREIGN_FILE_DE: String =
        "Der Server wurde nicht gestartet. Die Datei „{path}“ enthält Tabellen, ist aber keine ZenBon-Datenbank " +
            "(keine Versionskennung). Der Server verändert sie nicht. Bitte einen anderen Dateinamen (SQLITE_PATH) wählen."

    /** S1: `DATABASE_ENGINE` holds [value], which is neither `postgres` nor `sqlite`. */
    fun unknownEngine(value: String): String = UNKNOWN_ENGINE_DE.replace("{value}", value)

    /** S2: `sqlite` combined with an explicit `DATABASE_MODE=external`. */
    fun externalMode(): String = EXTERNAL_MODE_DE

    /** S3: the file or its directory at [path] cannot be created or opened, for [reason]. */
    fun unusable(
        path: String,
        reason: String,
    ): String = UNUSABLE_DE.replace("{path}", path).replace("{reason}", reason)

    /** S4: the file at [path] is at schema version [found], below the [baseline] this server can upgrade from. */
    fun tooOld(
        path: String,
        found: Int,
        baseline: Int,
    ): String =
        TOO_OLD_DE
            .replace("{path}", path)
            .replace("{found}", found.toString())
            .replace("{baseline}", baseline.toString())

    /** S12: the file at [path] is at schema version [found], newer than the [expected] this server knows. */
    fun tooNew(
        path: String,
        found: Int,
        expected: Int,
    ): String =
        TOO_NEW_DE
            .replace("{path}", path)
            .replace("{found}", found.toString())
            .replace("{expected}", expected.toString())

    /** S13: upgrading the file at [path] from [from] to [to] failed for [reason]; the pre-upgrade state is at [copy]. */
    fun upgradeFailed(
        path: String,
        from: Int,
        to: Int,
        reason: String,
        copy: String,
    ): String =
        UPGRADE_FAILED_DE
            .replace("{path}", path)
            .replace("{from}", from.toString())
            .replace("{to}", to.toString())
            .replace("{reason}", reason)
            .replace("{copy}", copy)

    /** S16: the copy of the file at [path] made before the upgrade could not be created or verified, for [reason]. */
    fun upgradeCopyFailed(
        path: String,
        reason: String,
    ): String = UPGRADE_COPY_FAILED_DE.replace("{path}", path).replace("{reason}", reason)

    /** S11: the INFO log line after a successful upgrade. */
    fun upgradedLog(
        path: String,
        from: Int,
        to: Int,
        copy: String,
    ): String =
        UPGRADED_LOG
            .replace("{path}", path)
            .replace("{from}", from.toString())
            .replace("{to}", to.toString())
            .replace("{copy}", copy)

    /** S14: engine `sqlite` was configured, [sqlite] holds no data and the PostgreSQL data directory [postgres] does. */
    fun sqliteBesidePostgresData(
        sqlite: String,
        postgres: String,
    ): String = SQLITE_BESIDE_POSTGRES_DATA_DE.replace("{sqlite}", sqlite).replace("{postgres}", postgres)

    /** S15: engine `postgres` (embedded) was configured, [postgres] holds no data and the SQLite file [sqlite] does. */
    fun postgresBesideSqliteData(
        postgres: String,
        sqlite: String,
    ): String = POSTGRES_BESIDE_SQLITE_DATA_DE.replace("{sqlite}", sqlite).replace("{postgres}", postgres)

    /** S5: the file at [path] holds tables but no ZenBon version marker. */
    fun foreignFile(path: String): String = FOREIGN_FILE_DE.replace("{path}", path)
}
