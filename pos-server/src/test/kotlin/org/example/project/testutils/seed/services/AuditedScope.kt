package org.example.project.testutils.seed.services

import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.log.AuditBridge
import org.example.project.utils.log.EntryLogHelper

// Audit fixtures on a TestDbScope (step 5 S4l). The static audit helpers (`ExceptionConverter`, `EntryLogHelper`)
// write through `AuditBridge`; a test without an app installs the scope's engine there itself.

/** [TestDbScope.open] with its engine installed into `AuditBridge`; close it with [closeAudited]. */
fun openAuditedScope(): TestDbScope = TestDbScope.open().also { AuditBridge.install(it.engine) }

/** Closes the scope. */
fun TestDbScope.closeAudited() = close()

/** One `entry_log` row through the production path (`EntryLogHelper.logOperation`, i.e. the installed auditor). */
fun TestDbScope.logOperation(
    type: ChangeEntityType,
    operation: LogOperation,
    entityId: String,
    entityName: String = "$type-$entityId",
) = seed.write { EntryLogHelper.logOperation(type = type, operation = operation, entityId = entityId, entityName = entityName) }

/**
 * One `entry_log` row with a chosen `created_at` (or a stored `type`/`operation` spelling no enum constant has), which
 * no repository writes: the audit repository stamps the shop clock. Returns the generated id.
 */
fun TestDbScope.entryLogRow(
    type: String,
    operation: String,
    entityId: String,
    entityName: String,
    createdAt: kotlinx.datetime.LocalDateTime,
    message: String? = null,
): Long =
    seed.rows.insert(
        "entry_log",
        "type" to type,
        "operation" to operation,
        "entity_id" to entityId,
        "entity_name" to entityName,
        "message" to message,
        "created_at" to createdAt,
    )

/** [entryLogRow] for an enum pair this build knows. */
fun TestDbScope.entryLogRow(
    type: ChangeEntityType,
    operation: LogOperation,
    entityId: String,
    entityName: String,
    createdAt: kotlinx.datetime.LocalDateTime,
    message: String? = null,
): Long = entryLogRow(type.name, operation.name, entityId, entityName, createdAt, message)
