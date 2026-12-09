package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.statistics.StatisticsDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.platform.linkedEmployeeInfo
import org.example.project.testutils.seed.sales.historicCancellation
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * UI review follow-up 6: the statistics operator rollups give a colleague's HR name only to a
 * caller holding `EMPLOYEE_READ`. Pinned through real requests, so the route really hands the
 * caller's capabilities to the service:
 *
 * - MANAGER (holds `EMPLOYEE_READ`) sees "Klara Kern";
 * - a purpose-built group with `REPORT_ALL_READ` but without `EMPLOYEE_READ` sees the whole shop
 *   but only the username — no seeded group splits these two, which is how a missing gate would
 *   look fine forever;
 * - the operator herself, a CASHIER (no `EMPLOYEE_READ`), sees her own figures under her username.
 *
 * One test per endpoint: by-employee and canceled-items here; the sessions leg is in
 * [StatisticsSessionsOperatorNameGateTest], still on H2 (its mapper loads the `TableSession` entity).
 */
@DisplayName("Statistics operator names follow EMPLOYEE_READ")
@Tag("testdb")
class StatisticsOperatorNameGateTest {
    private val window = "start_date=2000-01-01T00:00:00&end_date=2100-12-31T23:59:59"

    @Test
    fun `by-employee names the operator by HR name only for EMPLOYEE_READ`() =
        gateTest { client, callers ->
            suspend fun nameFor(token: String) =
                decode<StatisticsDto.PaginatedEmployeeGroupsResponseDto>(client, "/api/statistics/sales/by-employee?$window", token)
                    .employeeGroups
                    .single { it.employeeName == OPERATOR }
                    .displayName

            assertEquals("Klara Kern", nameFor(callers.manager))
            assertEquals(OPERATOR, nameFor(callers.reportAllWithoutHr))
            assertEquals(OPERATOR, nameFor(callers.operatorHerself))
        }

    @Test
    fun `canceled-items names the operator by HR name only for EMPLOYEE_READ`() =
        gateTest { client, callers ->
            suspend fun nameFor(token: String) =
                decode<StatisticsDto.CanceledItemsResponseDto>(client, "/api/statistics/sales/canceled-items?$window", token)
                    .canceledItems
                    .single()
                    .also { assertEquals(OPERATOR, it.employeeName, "the username field stays on the wire") }
                    .displayName

            assertEquals("Klara Kern", nameFor(callers.manager))
            assertEquals(OPERATOR, nameFor(callers.reportAllWithoutHr))
            assertEquals(OPERATOR, nameFor(callers.operatorHerself))
        }

    private class Callers(
        val manager: String,
        val reportAllWithoutHr: String,
        val operatorHerself: String,
    )

    private fun gateTest(block: suspend (HttpClient, Callers) -> Unit) =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                db.seed.manager()
                db.seed.manager(employeeNumber = "RPT001", username = REPORTER)
                seedReportAllWithoutHrGroup(db)
                seedOperatorWithSale(db)
            },
        ) { client, db ->
            // Assigned through the API, so the capability caches are invalidated as in production.
            val admin = TestAuthHelper.loginAsAdmin(client)
            assertEquals(
                HttpStatusCode.OK,
                client
                    .put("/api/employees/${idOf(db, REPORTER)}/permission-group") {
                        bearerAuth(admin)
                        setBody(TextContent("""{"groupCode":"$GROUP"}""", ContentType.Application.Json))
                    }.status,
                "precondition: the narrowed group must be assignable",
            )
            block(
                client,
                Callers(
                    manager = TestAuthHelper.loginAsManager(client),
                    reportAllWithoutHr = TestAuthHelper.loginAs(client, REPORTER),
                    operatorHerself = TestAuthHelper.loginAs(client, OPERATOR),
                ),
            )
        }

    private suspend inline fun <reified T> decode(
        client: HttpClient,
        path: String,
        token: String,
    ): T {
        val response = client.get(path) { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status, "GET $path")
        return testJson.decodeFromString<T>(response.bodyAsText())
    }

    private fun idOf(
        db: TestDbScope,
        username: String,
    ) = db.seed.employeeByUsername(username).id

    /** Whole-shop reporting without personnel data. `SELF_READ` only so the principal can log in. */
    private fun seedReportAllWithoutHrGroup(db: TestDbScope) {
        val groups = db.seed.repository<PermissionGroupRepository>()
        val created =
            db.seed.write {
                groups.createGroup(
                    code = GROUP,
                    name = "Reports without personnel data",
                    description = "holds REPORT_ALL_READ and deliberately not EMPLOYEE_READ",
                    capabilities = setOf(Capability.SELF_READ, Capability.REPORT_READ, Capability.REPORT_ALL_READ),
                )
            }
        check(created) { "group $GROUP exists already" }
    }

    /** The cashier `tbl_GATE` with a personnel record, one bill and one cancellation in her session. */
    private fun seedOperatorWithSale(db: TestDbScope) {
        val category = db.seed.category(name = "GateCat")
        val product = db.seed.createProduct(categoryId = category.id, productName = "Schnitzel", productNumber = "GATE-P1")
        val vat = db.seed.defaultVatRates().first()
        val tws = db.seed.tableWithSession(TABLE)
        val at = currentTimeStamp()
        val operator = db.seed.employeeByUsername(OPERATOR).id
        db.seed.linkedEmployeeInfo(operator, "Klara", "Kern", STAMP)

        db.seed.billRow(operator, tws.sessionId, "GATE-1", billAmount = "10.00", tips = "1.00", startTime = at)
        val item = db.seed.orderLine(tws.sessionId, product.id, vat, unitPrice = "4.5000", status = ItemStatus.CANCELLED)
        db.seed.historicCancellation(item, "dropped", operator, at, signingStatus = TseSigningStatus.PENDING)
    }

    private companion object {
        const val TABLE = "GATE"
        const val OPERATOR = "tbl_GATE"
        const val REPORTER = "reporter"
        const val GROUP = "REPORTS_WITHOUT_HR"
        val STAMP: LocalDateTime = LocalDateTime.parse("2026-10-01T10:00")
    }
}
