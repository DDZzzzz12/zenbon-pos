package org.example.project.features.setup

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.setup.VatDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.setup.data.service.VatRateGuard
import org.example.project.features.setup.data.service.VatServiceImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.operationAuditor
import org.example.project.testutils.seed.platform.zBon
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * A VAT rate that only a closing's VAT total (`tax_group`) references, with no order line booked at it (slice-5 ruling
 * Q3 (c)). Its delete used to pass `canDelete`, which counted order lines alone, and then failed on the foreign key: a
 * raw 500. A change of its rate passed the same check and re-keyed the closed Z-Bon's report. Both are refused with
 * 409 now, and the row is left as it was. On TestDb.
 */
@Tag("testdb")
@DisplayName("A VAT rate referenced only by a closing is neither deleted nor re-rated")
class VatDeleteReferencedByClosingTest {
    private fun TestDbScope.vatService() = VatServiceImpl(seed.repository(), engine.transactor, operationAuditor(), VatRateGuard)

    /** Rate B (0.07) referenced by one closing's VAT total and by nothing else; returns the admin's id. */
    private fun TestDbScope.seedClosingOnlyRate(): String {
        val shop = seed.shop()
        val admin = seed.admin()
        seed.defaultVatRates()
        val zBon = seed.zBon(shop.shopId, admin.id, LocalDateTime(2026, 3, 2, 8, 0), LocalDateTime(2026, 3, 2, 22, 0), nummer = 1L)
        // A closing's VAT total is written only by the closing itself: a fiscal fixture.
        seed.rows.insert(
            "tax_group",
            "vat_id" to "B",
            "net_amount" to BigDecimal("9.3458"),
            "tax_amount" to BigDecimal("0.6542"),
            "gross_amount" to BigDecimal("10.0000"),
            "zbon_id" to zBon,
        )
        return admin.id.toString()
    }

    private fun TestDbScope.rateOf(vatId: String): BigDecimal? =
        sql.rows("SELECT vat_rate FROM vat WHERE id = ?", vatId).singleOrNull()?.get("vat_rate") as BigDecimal?

    @Test
    fun `deleting a rate only a closing references is a 409, not a 500`() =
        testDbApp(
            setupData = { db ->
                val adminId = db.seedClosingOnlyRate()
                val vatService = db.vatService()

                val refusal = assertFailsWith<PosException> { runBlocking { vatService.deleteVatRate(adminId, "B") } }

                assertEquals(HttpStatusCode.Conflict, refusal.httpStatus)
                assertEquals(PosErrorCode.DELETE_HAS_REFERENCES, refusal.code)
                assertEquals("VatRate is referenced by order items, bills or closings and cannot be deleted", refusal.message)
                assertNotNull(db.rateOf("B"), "the refused delete left the row")
                Unit // JUnit5: without this the expression body returns non-Unit and the test is SILENTLY SKIPPED
            },
        ) { _, _ -> }

    @Test
    fun `changing the rate a closing references is refused as referenced`() =
        testDbApp(
            setupData = { db ->
                val adminId = db.seedClosingOnlyRate()
                val vatService = db.vatService()

                val refusal =
                    assertFailsWith<PosException> {
                        runBlocking { vatService.updateVatRate(adminId, "B", VatDto.UpdateVatRequestDto(vatRate = 0.16)) }
                    }

                assertEquals(HttpStatusCode.Conflict, refusal.httpStatus)
                assertEquals(PosErrorCode.VALIDATION_FAILED, refusal.code)
                assertEquals(true, refusal.message?.startsWith("VAT rate 'B' is referenced by recorded turnover"), refusal.message)
                assertEquals(0, BigDecimal("0.07").compareTo(db.rateOf("B")!!), "the rate is unchanged")
                Unit
            },
        ) { _, _ -> }
}
