package org.example.project.features.tse

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.error.PosErrorCode
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.tse.data.service.LiveSignLostReplyAudit
import org.example.project.features.tse.data.service.LostReplyVorgang
import org.example.project.features.tse.domain.TseSignOutcome
import org.example.project.infrastructure.errors.PosException
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.Collections
import kotlin.test.assertEquals

/** Follow-up 6(c): a live signing whose TSE answer was lost writes `TSE_POSSIBLE_DOUBLE_SIGN`, and nothing else does. */
@DisplayName("LiveSignLostReplyAudit")
class LiveSignLostReplyAuditTest {
    private val rows: MutableList<Map<String, Any?>> = Collections.synchronizedList(mutableListOf())

    private val request = LostReplyVorgang(TseEntityType.BILL, "42", "CLIENT-1", "Kassenbeleg-V1")

    @Test
    fun `a lost answer writes one row in either failure behaviour`() =
        runTest {
            for (behaviour in TseFailureBehavior.entries) {
                rows.clear()
                LiveSignLostReplyAudit(recordingAudit()).recordIfLost(request, failed(PosErrorCode.TSE_COMMUNICATION_TIMEOUT), behaviour)

                val row = rows.single()
                assertEquals("TSE_POSSIBLE_DOUBLE_SIGN", row["operation"])
                assertEquals("BILL", row["entityType"])
                assertEquals("42", row["entityId"])
                assertEquals("Live-Signierung BILL 42", row["entityName"])
                assertEquals("AUTOMATIC", row["authorizationType"])
                assertEquals(mapOf("processType" to "Kassenbeleg-V1", "failureBehavior" to behaviour.name), row["metadata"])
            }
        }

    @Test
    fun `a signature, no signature or a device that was never reached writes nothing`() =
        runTest {
            val audit = LiveSignLostReplyAudit(recordingAudit())
            audit.recordIfLost(request, TseSignOutcome.Signed, TseFailureBehavior.QUEUE)
            audit.recordIfLost(request, TseSignOutcome.NoSignature, TseFailureBehavior.QUEUE)
            for (code in listOf(PosErrorCode.TSE_UNREACHABLE, PosErrorCode.TSE_CONNECTION_FAILED, PosErrorCode.TSE_NOT_OPERATIONAL)) {
                audit.recordIfLost(request, failed(code), TseFailureBehavior.QUEUE)
            }

            assertEquals(emptyList(), rows.toList())
        }

    @Test
    fun `a failed audit write does not fail the sale`() =
        runTest {
            LiveSignLostReplyAudit(failingAudit()).recordIfLost(request, failed(PosErrorCode.TSE_COMMUNICATION_TIMEOUT), TseFailureBehavior.FAIL)
        }

    private fun failed(code: PosErrorCode) = TseSignOutcome.Failed(PosException(code, HttpStatusCode.ServiceUnavailable, code.name))

    /** Records the named arguments of each `logTransaction` call; every other call fails. */
    private fun recordingAudit(): TransactionAuditService = auditProxy { names, args -> rows += names.zip(args.toList()).toMap() }

    private fun failingAudit(): TransactionAuditService = auditProxy { _, _ -> throw IllegalStateException("audit table gone") }

    private fun auditProxy(onLog: (List<String>, Array<Any?>) -> Unit): TransactionAuditService =
        Proxy.newProxyInstance(TransactionAuditService::class.java.classLoader, arrayOf(TransactionAuditService::class.java)) { _, method, args ->
            when (method.name) {
                "toString" -> "Audit"
                "hashCode" -> 0
                "equals" -> false
                "logTransaction" -> {
                    // The last argument is the continuation; the parameter names come from the interface's Kotlin signature.
                    val names = LOG_TRANSACTION_PARAMETERS
                    onLog(names, args!!.copyOfRange(0, names.size))
                    ""
                }
                else -> throw AssertionError("unexpected call ${method.name}")
            }
        } as TransactionAuditService

    private companion object {
        val LOG_TRANSACTION_PARAMETERS =
            listOf(
                "employeeId",
                "employeeName",
                "employeeNumber",
                "authorizationType",
                "authorizingManagerId",
                "operation",
                "entityType",
                "entityId",
                "entityName",
                "beforeState",
                "afterState",
                "deviceId",
                "ipAddress",
                "reason",
                "fiscalRecordId",
                "metadata",
                "traceId",
            )
    }
}
