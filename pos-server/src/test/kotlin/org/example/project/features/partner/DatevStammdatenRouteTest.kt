package org.example.project.features.partner

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.withCharset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.datev.Kontenrahmen
import org.example.project.core.utils.datev.DatevAccountMappingDefaults
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.createSupplier
import org.example.project.testutils.seed.accounting.datevSetting
import org.example.project.testutils.seed.accounting.fx
import org.example.project.testutils.seed.accounting.withCreditorNo
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Debitoren-/Kreditorenstamm endpoint, and the gate in front of it.
 *
 * Two things are unproven anywhere else. The first is the gate: `PartnerRules` requires an
 * [org.example.project.infrastructure.security.AccessLevel.AllOf] of `CREDITOR_READ` **and**
 * `DEBTOR_READ`, because the file carries both kinds of master data in one download — and a declared
 * arm that is not wired reads to everyone as protection the server does not apply. `AccessDecision`
 * unit tests cannot show the wiring; only a real request from a principal holding one half can.
 *
 * The second is the charset. [DatevStammdatenExportTest] proves the *resolver*, and the fiscal-export
 * tests prove the *bytes*, but neither proves the route hands those bytes over as ISO-8859-1 and
 * intact. That is the defect this slice has been guarding against throughout: a file that decodes as
 * UTF-8 without error and reaches the advisor with every umlaut mangled.
 */
@Tag("testdb")
@DisplayName("DATEV Stammdaten export route")
class DatevStammdatenRouteTest {
    private lateinit var db: TestDbScope

    private fun bind(scope: TestDbScope) {
        db = scope
    }

    private val suppliers by lazy { db.seed.repository<SupplierRepository>() }

    /** A creditor whose name only survives the round trip if the charset is right. */
    private val umlautName = "Käsehändler Müller GmbH"

    private fun baseData(scope: TestDbScope) {
        db = scope
        scope.seed.shop()
        scope.seed.admin()
        scope.seed.manager()
    }

    /**
     * Berater-/Mandantennummer and the account mapping the Sachkontenrahmen is read from.
     *
     * The export refuses rather than defaults when these are missing, so without them every case
     * here would fail on a 400/409 and prove nothing about the gate.
     */
    private fun seedDatevConfig() {
        val shopId = db.fx.firstShopId()
        db.seed.datevSetting(
            shopId,
            ConfigKey.DATEV_XML_CONFIG,
            buildJsonObject {
                put("enabled", true)
                put("consultantNumber", "12345")
                put("clientNumber", "67890")
            },
        )
        val mapping = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR03, nonCashPaymentTypes = emptyList())
        db.seed.datevSetting(shopId, ConfigKey.DATEV_ACCOUNT_MAPPING, Json.encodeToJsonElement(mapping).jsonObject)
    }

    private fun seedCreditor() {
        db.seed.write {
            suppliers.withCreditorNo(suppliers.createSupplier(name = umlautName, vatId = "DE123456789"), "70001")
        }
    }

    /**
     * A group holding the creditor half of the pair and deliberately not the debtor half.
     *
     * Built as a row rather than taken from [org.example.project.core.auth.CapabilityBundles],
     * because no seeded bundle splits these two — MANAGER and ACCOUNTANT both carry `CREDITOR_READ`
     * and `DEBTOR_READ`, which is precisely how an unwired `AllOf` would look fine forever.
     * `SELF_READ` is in the set only so the principal can log in and read its own profile; without
     * it the login flow, not the gate, is what would fail.
     */
    private fun seedCreditorReadOnlyGroup() {
        db.seed.write {
            check(
                db.seed.repository<PermissionGroupRepository>().createGroup(
                    "CREDITOR_READ_ONLY",
                    "Creditor read only",
                    "holds CREDITOR_READ and deliberately not DEBTOR_READ",
                    setOf(Capability.SELF_READ, Capability.CREDITOR_READ),
                ),
            )
        }
    }

    private fun employeeId(username: String): String =
        db.seed
            .employeeByUsername(username)
            .id
            .toString()

    @Test
    fun `a caller holding both read capabilities downloads the file`() =
        testDbApp(
            setupData = { db ->
                baseData(db)
            },
        ) { client, _ ->
            seedDatevConfig()
            seedCreditor()
            // MANAGER carries CREDITOR_READ and DEBTOR_READ both.
            val token = TestAuthHelper.loginAsManager(client)

            val response = client.get("/api/partners/export/datev-stammdaten") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status)

            // Decoded as ISO-8859-1 on purpose — the charset the builder writes and the header
            // declares. UTF-8 here would either throw or, worse, quietly produce mojibake.
            val body = String(response.readRawBytes(), Charsets.ISO_8859_1)
            assertTrue(
                body.startsWith("\"EXTF\";700;16;\"Debitoren/Kreditoren\";5;"),
                "the file must open with the Debitoren/Kreditoren metadata header, was: ${body.take(60)}",
            )
            assertTrue(
                body.contains(umlautName),
                "an umlaut in a party name must survive the round trip byte for byte",
            )

            val contentType = response.headers[HttpHeaders.ContentType]
            assertEquals(
                ContentType("text", "csv").withCharset(Charsets.ISO_8859_1).toString(),
                contentType,
                "DATEV reads ISO-8859-1; declaring UTF-8 would make every correct byte render wrong",
            )
            // The name is what the operator ends up with on disk, so it is part of the contract.
            assertTrue(
                response.headers[HttpHeaders.ContentDisposition]?.contains("EXTF_DebitorenKreditoren.csv") == true,
                "the download must be named by the export, was: ${response.headers[HttpHeaders.ContentDisposition]}",
            )
            // The report a CSV body cannot carry.
            assertEquals("1", response.headers["X-Export-Account-Count"])
            assertEquals("0", response.headers["X-Export-Skipped-Count"])
            assertEquals("0", response.headers["X-Export-Warning-Count"])
        }

    @Test
    fun `a caller holding only CREDITOR_READ is refused`() =
        testDbApp(
            setupData = { db ->
                baseData(db)
                db.seed.manager(employeeNumber = "CRD002", username = "creditorreadonly")
                seedCreditorReadOnlyGroup()
            },
        ) { client, _ ->
            seedDatevConfig()
            seedCreditor()

            // Assigned through the API rather than by hand, so the resolver's caches are invalidated
            // exactly as they are in production.
            val adminToken = TestAuthHelper.loginAsAdmin(client)
            assertEquals(
                HttpStatusCode.OK,
                client
                    .put("/api/employees/${employeeId("creditorreadonly")}/permission-group") {
                        bearerAuth(adminToken)
                        setBody(TextContent("""{"groupCode":"CREDITOR_READ_ONLY"}""", ContentType.Application.Json))
                    }.status,
                "precondition: the narrowed group must be assignable",
            )

            val token = TestAuthHelper.loginAs(client, "creditorreadonly")

            // The same principal on the creditor-only sibling route must pass. Without this, a 403
            // below would equally be explained by a broken login, an unassigned group or a stale
            // capability cache — anything but the missing DEBTOR_READ.
            assertEquals(
                HttpStatusCode.OK,
                client.get("/api/partners/duplicates") { bearerAuth(token) }.status,
                "precondition: CREDITOR_READ alone must still reach a CREDITOR_READ route",
            )

            assertEquals(
                HttpStatusCode.Forbidden,
                client.get("/api/partners/export/datev-stammdaten") { bearerAuth(token) }.status,
                "the file carries debtor master data too, so one half of the pair must not be enough",
            )
        }
}
