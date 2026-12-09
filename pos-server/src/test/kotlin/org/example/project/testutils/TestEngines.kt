package org.example.project.testutils

import org.example.project.db.EngineKind

/**
 * The engine a test run targets, from the system property `pos.test.engine` (`sqlite` or `postgres`; unset means
 * Postgres). [TestDb.newEngineDatabase] (so `TestDbScope`/`testDbApp`) and [TestDb.newGoldenDatabase] follow it;
 * `:pos-server:sqliteGoldenTest` and `:pos-server:sqliteRaceTest` set it to `sqlite`.
 */
object TestEngines {
    const val PROPERTY = "pos.test.engine"

    val current: EngineKind get() = parse(System.getProperty(PROPERTY))

    internal fun parse(value: String?): EngineKind =
        when (value?.trim()?.lowercase()) {
            null, "", "postgres" -> EngineKind.POSTGRES
            "sqlite" -> EngineKind.SQLITE
            else -> throw IllegalArgumentException("$PROPERTY must be 'sqlite' or 'postgres', got '$value'")
        }
}
