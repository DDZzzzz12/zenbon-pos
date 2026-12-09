package org.example.project.features.tse

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.tse.data.service.TseSigningQueueServiceImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.fiscal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/** E2E R2-4: a backlog is signed in the order the Vorgänge happened, whatever their type. */
@Tag("testdb")
class QueueDrainOrderTest {
    private lateinit var db: TestDbScope

    private val device = ScriptedTseSignProvider()
    private lateinit var svc: TseSigningQueueServiceImpl

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        svc =
            db.fiscal.queueService(device, db.fiscal.auditService(Json))
    }

    @AfterEach
    fun teardown() = db.close()

    /** Enqueues a Vorgang and backdates it, the way the E2E backlog built up over the outage. */
    private fun queued(
        ref: String,
        type: TseEntityType,
        createdAt: String,
    ) {
        val id =
            runBlocking {
                svc
                    .enqueue(
                        referenceId = ref,
                        entityType = type,
                        processType = if (type == TseEntityType.BILL) "Kassenbeleg-V1" else "Bestellung-V1",
                        processData = if (type == TseEntityType.BILL) "Beleg^10.00_0.00_0.00_0.00_0.00^10.00:Bar" else "1;\"Pils\";4.50",
                        clientId = "TER-008",
                        reason = TseLateSigningReason.TSE_UNAVAILABLE,
                        reasonText = "test",
                    ).id
            }
        db.seed.write { db.seed.rows.update("tse_signing_queue", set = mapOf("created_at" to LocalDateTime.parse(createdAt)), where = mapOf("id" to id)) }
    }

    @Test
    fun `the order, its Storno and the bill are signed in the order they happened`() {
        // Enqueued in a DIFFERENT order than they happened, so passing proves the drain follows
        // created_at — not the row id, and not the entity type's priority.
        queued("5179", TseEntityType.BILL, "2026-09-21T11:18:30")
        queued("9317", TseEntityType.ORDER, "2026-09-21T10:51:56")
        // A numeric reference: the queue resolves a non-UUID cancellation reference through its legacy
        // "id;id" parser, and a non-numeric one would fail that parse.
        queued("4711", TseEntityType.CANCELLATION, "2026-09-21T10:53:00")

        runBlocking { svc.processBatch(batchSize = 50) }

        val signedInTanrOrder = db.sql.strings("SELECT reference_id FROM tse_transaction ORDER BY transaction_number")
        assertEquals(listOf("9317", "4711", "5179"), signedInTanrOrder)
    }

    @Test
    fun `a device that drops out mid-batch ends the batch, and the rest keep their turn`() {
        queued("1", TseEntityType.ORDER, "2026-09-21T10:00:00")
        queued("2", TseEntityType.ORDER, "2026-09-21T10:01:00")
        device.failNext("start", PosException(PosErrorCode.TSE_CONNECTION_FAILED, HttpStatusCode.ServiceUnavailable, "gone"))

        runBlocking { svc.processBatch(batchSize = 50) }

        val entries =
            db.sql.rows("SELECT reference_id, signing_status, retry_count FROM tse_signing_queue ORDER BY reference_id").map {
                Triple(it["reference_id"] as String, TseSigningStatus.valueOf(it["signing_status"] as String), it["retry_count"] as Int)
            }
        // B6(a): the device was never reached, so the attempt is not counted either.
        assertEquals(Triple("1", TseSigningStatus.QUEUED, 0), entries[0])
        assertEquals(Triple("2", TseSigningStatus.PENDING, 0), entries[1], "not attempted, so no retry burned")
        assertEquals(listOf("start"), device.calls)
    }
}
