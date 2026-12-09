package org.example.project.testutils

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.testutils.seed.TestDbScope
import kotlin.test.assertEquals

/**
 * A token for the read-only AUDITOR group, the weakest human principal for the 403 half of a capability split: it
 * holds the read tiers (bills, tables, catalog, orders) and none of the printer, table-write, config-write or
 * catalog-manage capabilities. [TestDbScope.seed] must already hold an admin; the auditor employee is created here
 * and moved into the group over the real route, then logged in.
 */
suspend fun HttpClient.loginAsAuditor(
    db: TestDbScope,
    adminToken: String,
): String {
    db.seed.manager(employeeNumber = "AUD001", username = "auditor")
    val auditorId = db.seed.employeeByUsername("auditor").id
    val assign =
        put("/api/employees/$auditorId/permission-group") {
            bearerAuth(adminToken)
            setBody(TextContent("""{"groupCode":"AUDITOR"}""", ContentType.Application.Json))
        }
    assertEquals(HttpStatusCode.OK, assign.status, assign.bodyAsText())
    return TestAuthHelper.loginAs(this, "auditor")
}
