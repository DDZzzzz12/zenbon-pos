package org.example.project.features.kassenbuch

import io.ktor.http.HttpStatusCode
import org.example.project.core.error.PosErrorCode
import org.example.project.features.kassenbuch.domain.service.DatevApExportService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The two 404s of the DATEV AP export are raised inside the snapshot's `Transactor.run` and must reach the
 * caller as the same [PosException], not wrapped by the transaction boundary.
 */
@DisplayName("DATEV AP export — the snapshot's 404s surface through the transaction")
@Tag("testdb")
class DatevApExportNotFoundTest {
    private lateinit var db: TestDbScope

    private fun service(): DatevApExportService = GlobalContext.get().get()

    @Test
    fun `no shop 1 is a 404 naming the default shop`() {
        testDbApp(setupData = {
            db = it
            db.seed.admin()
        }) { _, _ ->
            val refusal = assertFailsWith<PosException> { service().exportTransient("2026-03-01", "2026-03-31", UUID.randomUUID(), false) }

            assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, refusal.code)
            assertEquals(HttpStatusCode.NotFound, refusal.httpStatus)
            assertEquals("Default shop not found", refusal.message)
        }
    }

    @Test
    fun `an empty period is a 404 naming the date range`() {
        testDbApp(setupData = {
            db = it
            db.seed.shop()
            db.seed.admin()
        }) { _, _ ->
            val refusal = assertFailsWith<PosException> { service().exportTransient("2026-03-01", "2026-03-31", UUID.randomUUID(), false) }

            assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, refusal.code)
            assertEquals(HttpStatusCode.NotFound, refusal.httpStatus)
            assertEquals("No invoices found for the specified date range", refusal.message)
        }
    }
}
