package org.example.project.features.audit.domain.repository

import org.example.project.features.audit.domain.models.AuditActor

/** Resolves who and where an audit row names. Plain data access: runs inside the caller's transaction. */
interface AuditActorLookup {
    /**
     * The employee whose id (a UUID string) or employee number is [idOrNumber], or null. An id match wins
     * over a number match.
     */
    fun employeeByIdOrNumber(idOrNumber: String): AuditActor?

    /** The TSE client id (`terminals.terminal_id`) of the terminal paired as [deviceId], or null. */
    fun terminalClientIdForDevice(deviceId: String): String?
}
