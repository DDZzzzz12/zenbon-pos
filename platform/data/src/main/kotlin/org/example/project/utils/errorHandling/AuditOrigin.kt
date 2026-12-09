package org.example.project.utils.errorHandling

import kotlinx.coroutines.currentCoroutineContext
import org.example.project.features.auth.data.ApprovalAuthorization
import org.slf4j.MDC

/**
 * What an audit row takes from the caller's coroutine, captured at the very start of the operation:
 * the request's trace id (MDC is thread-local, and the row is written on another thread) and the remote
 * approval the action runs under (a coroutine-context element the row's own transaction does not carry).
 */
internal data class AuditOrigin(
    val traceId: String?,
    val approval: ApprovalAuthorization?,
) {
    companion object {
        /** Mirrors `TRACE_ID_MDC_KEY` in platform-server (TraceIdMdcKey.kt); platform-data must not depend on Ktor. */
        private const val TRACE_ID_MDC_KEY = "traceId"

        /** Captures the origin on the calling coroutine; call it before anything can switch threads. */
        suspend fun capture(): AuditOrigin = AuditOrigin(MDC.get(TRACE_ID_MDC_KEY), currentCoroutineContext()[ApprovalAuthorization])
    }
}
