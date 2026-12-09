package org.example.project.features.partner

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.partner.BusinessPartnerDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.createDebtor
import org.example.project.testutils.seed.accounting.createSupplier
import org.example.project.testutils.seed.accounting.fx
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The merge endpoint over HTTP, and the gate in front of it.
 *
 * `PartnerRules` gates `POST /api/partners/merge` on an [org.example.project.infrastructure.security.AccessLevel.AllOf]
 * of `CREDITOR_WRITE` **and** `DEBTOR_WRITE` — one merge re-points a creditor role and a debtor role,
 * so a bookkeeper holding one side must not be able to restructure the other.
 *
 * Until this test, that policy was proven only against `AccessDecision.check` in isolation and
 * against the registry's own consistency checks. Neither shows the arm is *wired*: a declared-but-
 * unenforced arm reads to everyone as protection the server does not actually apply. What is new
 * here is a real request from a real principal holding one half.
 *
 * The mirror case (`DEBTOR_WRITE` only) is deliberately **not** repeated here. `AccessDecisionAllOfTest`
 * already covers both directions of the set arithmetic; what is unproven is the wiring, and one
 * direction demonstrates that the plugin consults the `AllOf` arm at all.
 */
@Tag("testdb")
@DisplayName("Partner merge route")
class PartnerMergeRouteTest {
    private lateinit var db: TestDbScope

    private fun bind(scope: TestDbScope) {
        db = scope
    }

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val suppliers by lazy { db.seed.repository<SupplierRepository>() }
    private val debtors by lazy { db.seed.repository<DebtorRepository>() }

    /** The two roles are created independently, so they land on two separate parties. */
    private data class TwoParties(
        val creditorPartyId: Long,
        val debtorPartyId: Long,
    )

    private fun seedTwoParties(): TwoParties =
        db.seed.write {
            val supplier = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            val debtor =
                debtors.createDebtor(
                    db.fx.firstShopId(),
                    name = "Metro AG",
                    vatId = "DE123456789",
                )
            TwoParties(supplier.party.id, debtor.partnerId)
        }

    private fun mergeBody(parties: TwoParties) =
        json.encodeToString(
            BusinessPartnerDto.MergeRequestDto(
                survivorId = parties.creditorPartyId,
                losingId = parties.debtorPartyId,
            ),
        )

    /**
     * A group holding the creditor half and not the debtor half.
     *
     * Built as a row rather than picked from [org.example.project.core.auth.CapabilityBundles],
     * because no seeded bundle splits the two — MANAGER and ACCOUNTANT both carry the pair, which is
     * precisely why the gate would look fine while doing nothing. `SELF_READ` is in the set only so
     * the principal can read its own profile; without it the login flow, not the gate, is what
     * would fail.
     */
    private fun seedCreditorOnlyGroup() {
        db.seed.write {
            check(
                db.seed.repository<PermissionGroupRepository>().createGroup(
                    "CREDITOR_ONLY",
                    "Creditor only",
                    "holds CREDITOR_WRITE and deliberately not DEBTOR_WRITE",
                    setOf(Capability.SELF_READ, Capability.CREDITOR_READ, Capability.CREDITOR_WRITE),
                ),
            )
        }
    }

    private fun employeeId(username: String): String =
        db.seed
            .employeeByUsername(username)
            .id
            .toString()

    private fun baseData(scope: TestDbScope) {
        db = scope
        scope.seed.shop()
        scope.seed.admin()
        scope.seed.manager()
    }

    @Test
    fun `a caller holding both write capabilities merges the two parties`() =
        testDbApp(setupData = { baseData(it) }) { client, _ ->
            val parties = seedTwoParties()
            // MANAGER carries CREDITOR_WRITE and DEBTOR_WRITE both.
            val token = TestAuthHelper.loginAsManager(client)

            val merged =
                client.post("/api/partners/merge") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(mergeBody(parties))
                }
            assertEquals(HttpStatusCode.NoContent, merged.status)

            db.seed.write {
                assertEquals(
                    parties.creditorPartyId,
                    db.fx.suppliers
                        .all()
                        .single()
                        .partner.id,
                )
                assertEquals(
                    parties.creditorPartyId,
                    db.fx.debtors
                        .all()
                        .single()
                        .partner.id,
                    "the debtor role must have moved onto the survivor",
                )
                assertEquals(
                    parties.creditorPartyId,
                    db.fx.partners
                        .findById(parties.debtorPartyId)
                        ?.mergedInto
                        ?.id,
                )
            }
        }

    @Test
    fun `a caller holding only CREDITOR_WRITE is refused, and nothing moves`() =
        testDbApp(
            setupData = { db ->
                baseData(db)
                db.seed.manager(employeeNumber = "CRD001", username = "creditoronly")
                seedCreditorOnlyGroup()
            },
        ) { client, _ ->
            val parties = seedTwoParties()

            // Assign through the API rather than by hand, so the resolver's caches are invalidated
            // exactly as they are in production.
            val adminToken = TestAuthHelper.loginAsAdmin(client)
            assertEquals(
                HttpStatusCode.OK,
                client
                    .put("/api/employees/${employeeId("creditoronly")}/permission-group") {
                        bearerAuth(adminToken)
                        setBody(TextContent("""{"groupCode":"CREDITOR_ONLY"}""", ContentType.Application.Json))
                    }.status,
                "precondition: the narrowed group must be assignable",
            )

            val token = TestAuthHelper.loginAs(client, "creditoronly")
            val refused =
                client.post("/api/partners/merge") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(mergeBody(parties))
                }
            assertEquals(
                HttpStatusCode.Forbidden,
                refused.status,
                "holding one half of the pair must not be enough to restructure the other",
            )

            // A status assertion alone would also pass if the gate rejected *after* the write, so
            // the refusal has to be shown to have cost the database nothing.
            db.seed.write {
                assertNull(
                    db.fx.partners
                        .findById(parties.debtorPartyId)
                        ?.mergedInto,
                    "a refused merge must not have pointed the losing party anywhere",
                )
                assertEquals(
                    parties.creditorPartyId,
                    db.fx.suppliers
                        .all()
                        .single()
                        .partner.id,
                )
                assertEquals(
                    parties.debtorPartyId,
                    db.fx.debtors
                        .all()
                        .single()
                        .partner.id,
                    "the debtor role must still sit on its own party",
                )
            }
        }

    @Test
    fun `reading a merged-away id answers with the survivor`() =
        testDbApp(setupData = { baseData(it) }) { client, _ ->
            val parties = seedTwoParties()
            val token = TestAuthHelper.loginAsManager(client)

            assertEquals(
                HttpStatusCode.NoContent,
                client
                    .post("/api/partners/merge") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(mergeBody(parties))
                    }.status,
            )

            // The soft merge keeps the losing row so stored references keep resolving; this is the
            // only case that exercises the route's pointer-following read.
            val fetched = client.get("/api/partners/${parties.debtorPartyId}") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, fetched.status)
            assertEquals(
                parties.creditorPartyId,
                json.decodeFromString<BusinessPartnerDto.ResponseDto>(fetched.bodyAsText()).id,
                "an id that was merged away must answer with the company it became",
            )
        }
}
