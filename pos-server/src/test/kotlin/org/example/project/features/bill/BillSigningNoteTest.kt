package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A single-bill read carries the Nachsignierung note (tse_late_signing); a bill signed on time none. On TestDb (step 5
 * S4e): the QUEUED bills are historic rows (the row builder), the note goes through `TseLateSigningRepository`.
 */
@Tag("testdb")
class BillSigningNoteTest {
    private fun TestSeed.newBill(
        number: String,
        admin: UUID,
    ): Long {
        val tws = tableWithSession("BSN$number")
        val now = currentTimeStamp()
        return historicBill(BillRow(admin, tws.sessionId, number, "10.00", "10.00", now, now, signingStatus = TseSigningStatus.QUEUED))
    }

    @Test
    fun `a queued bill's detail carries its reason, and a bill never queued carries none`() =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                val admin = db.seed.admin().id
                val queuedId = db.seed.newBill("7001", admin)
                val onTimeId = db.seed.newBill("7002", admin)
                db.seed.write {
                    db.seed.repository<TseLateSigningRepository>().recordQueued(
                        TseEntityType.BILL,
                        queuedId.toString(),
                        currentTimeStamp(),
                        TseLateSigningReason.TSE_UNAVAILABLE,
                        "TSE_HARDWARE_NOT_FOUND: TSE hardware not found",
                    )
                }
                val service = GlobalContext.get().get<BillService>()

                val queued = runBlocking { service.getBillById(queuedId.toString()) }
                val note = assertNotNull(queued.tseSigningNote)
                assertTrue(note.pending)
                assertEquals("TSE_UNAVAILABLE", note.reasonCode)
                assertEquals("TSE_HARDWARE_NOT_FOUND: TSE hardware not found", note.reasonText)

                assertNull(runBlocking { service.getBillByNumber("7002") }.tseSigningNote)
                assertNull(runBlocking { service.getBillById(onTimeId.toString()) }.tseSigningNote)
            },
        ) { _, _ -> }
}
