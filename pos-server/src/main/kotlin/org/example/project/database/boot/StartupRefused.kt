package org.example.project.database.boot

/**
 * Thrown by the boot when the database is in a state the server must not touch (see [BootState.Refuse]). The message is
 * the operator-facing text of [SchemaRefusalMessage]; [differences] are what differed, for the log.
 */
class StartupRefused(
    message: String,
    val differences: List<String>,
) : IllegalStateException(message)
