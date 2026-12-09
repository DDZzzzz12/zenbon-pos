package org.example.project.features.dsfinvk

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.testApp
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * QA finding NF-3 (rt44): on a shop with no designated signing till every Z-Bon leaves one Kassenbuch
 * aggregate row (`NOT_APPLICABLE`, no TSE transaction). The export drops that row
 * (`!isZbonAggregate`) but the pre-export check counted it as a missing TSE signature, so every
 * closing warned "1 transactions are missing TSE signatures (1 cash book entries)" about a signature
 * that never existed. A real Kassenbuch entry without a signature must still be counted.
 */
@Tag("testdb")
@DisplayName("DSFinV-K validation — the Z-Bon aggregate row is not a missing signature (NF-3)")
class DsfinvkValidateAggregateRowTest {
    private lateinit var db: FiscalTestDb

    @BeforeEach
    fun openDb() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun closeDb() = db.close()

    @Test
    fun `an unsigned Z-Bon aggregate row is not reported as a missing TSE signature`() =
        testAppWithClosing(aggregate = true) { client ->
            val result = validate(client)

            assertEquals(0, result.missingTseCount, result.toString())
            assertTrue(result.warnings.none { it.contains("missing TSE signatures") }, result.warnings.toString())
        }

    @Test
    fun `a real Kassenbuch entry without a TSE transaction is still counted`() =
        testAppWithClosing(aggregate = false) { client ->
            val result = validate(client)

            assertEquals(1, result.missingTseCount, result.toString())
            assertTrue(result.warnings.any { it.contains("1 cash book entries") }, result.warnings.toString())
        }

    private suspend fun validate(client: HttpClient): DsfinvkExportDto.ValidationResultDto {
        val token = TestAuthHelper.loginAsAdmin(client)
        val response = client.get("/api/v1/dsfinvk/validate?startDate=2026-09-25&endDate=2026-09-25") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return testJson.decodeFromString(response.bodyAsText())
    }

    private fun testAppWithClosing(
        aggregate: Boolean,
        block: suspend (HttpClient) -> Unit,
    ) = testApp(
        engine = { db.engine },
        setupData = {
            val now = currentTimeStamp()
            db.fiscal.terminal(
                deviceId = "unknown",
                clientId = "TERM-TEST",
                registeredAt = now,
                lastSeenAt = now,
            )
            val admin = db.seed.adminOrNew()
            val shop = db.seed.shop()
            val z1 =
                db.fiscal.zBon(
                    shopId = shop.shopId,
                    employeeId = admin.id,
                    startTime = LocalDateTime(2026, 9, 25, 8, 0),
                    endTime = LocalDateTime(2026, 9, 25, 21, 0),
                    cancelledAmount = BigDecimal.ZERO,
                    totalDiscounts = BigDecimal.ZERO,
                    totalPosRevenue = BigDecimal.ZERO,
                    adminTip = BigDecimal.ZERO,
                    openingBalance = BigDecimal.ZERO,
                    expenses = BigDecimal.ZERO,
                    cashRevenue = BigDecimal.ZERO,
                    closingBalance = BigDecimal.ZERO,
                    createdAt = LocalDateTime(2026, 9, 25, 21, 0),
                    trainingRevenue = BigDecimal.ZERO,
                    trainingBillCount = 0,
                    refundAmount = BigDecimal.ZERO,
                    stornoBillCount = 0,
                    zbonNummer = 1,
                )
            db.fiscal.kassenbuchHeader(
                shopId = shop.shopId,
                cashBookId = db.seed.fiscalBook(shop.shopId).id,
                employeeId = admin.id,
                entryType = KassenbuchEntryType.CASH_DEPOSIT,
                belegNr = "2026-09-0001",
                belegDatum = "25.09.2026",
                belegtext = if (aggregate) "ZBon Nr. 1" else "Einlage",
                waehrung = "EUR",
                totalAmount = BigDecimal("5.00"),
                currentBalance = BigDecimal("5.00"),
                createdAt = LocalDateTime(2026, 9, 25, 21, 0),
                isLocked = true,
                zBonId = z1,
                isZbonAggregate = aggregate,
                tseSigningStatus = if (aggregate) TseSigningStatus.NOT_APPLICABLE else TseSigningStatus.PENDING,
            )
        },
    ) { client -> block(client) }
}
