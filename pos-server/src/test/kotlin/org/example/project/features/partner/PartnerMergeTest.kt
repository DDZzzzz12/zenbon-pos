package org.example.project.features.partner

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.partner.data.service.BusinessPartnerServiceImpl
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.infrastructure.plugins.TRACE_ID_MDC_KEY
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createDebtor
import org.example.project.testutils.seed.accounting.createSupplier
import org.example.project.testutils.seed.transactionAuditService
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Declaring two parties the same company.
 *
 * The merge is **soft**: the losing row stays, pointing at the survivor, so the decision is
 * reversible and every stored reference to the loser keeps resolving.
 */
@Tag("testdb")
@DisplayName("Partner merge")
class PartnerMergeTest : AccountingScopeTest() {
    private val partners by lazy { BusinessPartnerRepositoryImpl(repository<DatabaseEngine>(), ::currentTimeStamp) }
    private val suppliers by lazy { repository<SupplierRepository>() }
    private val debtors by lazy { repository<DebtorRepository>() }

    private fun service() =
        BusinessPartnerServiceImpl(
            partners = partners,
            suppliers = suppliers,
            debtors = debtors,
            employees = repository<EmployeeRepository>(),
            auditService = seed.transactionAuditService(Json),
            tx = repository<Transactor>(),
        )

    /**
     * Hygiene, NOT load-bearing here — and I checked rather than assuming.
     *
     * Deleting this line leaves all six green even with `@Order` forcing the trace-id test to run
     * first, because each `testApp` block runs on its own coroutine and the MDC set inside one does
     * not reach the next. That differs from `AuditTraceIdTest`, which uses plain `runBlocking` on
     * the JUnit thread and where the same deletion genuinely does leak. Kept because it costs
     * nothing and the difference was a property of `testApp`, not something this class should rely on.
     */
    @AfterEach
    fun clearTraceId() {
        MDC.remove(TRACE_ID_MDC_KEY)
    }

    /** Two parties naming the same company, ready to be merged. Returns `survivorId to losingId`. */
    private fun mergeablePair(): Pair<Long, Long> =
        tx {
            val supplier = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            val debtor =
                debtors.createDebtor(
                    seededShopId,
                    name = "Metro AG",
                    vatId = "DE123456789",
                )
            supplier.party.id to debtor.partnerId
        }

    /** The single `MERGE_BUSINESS_PARTNER` row, or a failure if there is not exactly one. */
    private fun theMergeRow(): Map<String, Any?> =
        db.sql
            .rows(
                "SELECT * FROM transaction_audit_log WHERE operation = ?",
                TransactionAuditDto.TransactionOperation.MERGE_BUSINESS_PARTNER.name,
            ).single()

    @Test
    fun `roles move to the survivor and the losing party is kept, pointing at it`() {
        val ids =
            tx {
                val supplier = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
                val debtor =
                    debtors.createDebtor(
                        seededShopId,
                        name = "Metro AG",
                        vatId = "DE123456789",
                    )
                supplier.party.id to debtor.partnerId
            }
        val (survivorId, losingId) = ids

        runBlocking { service().merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = "emp-1") }

        tx {
            assertEquals(
                survivorId,
                fx.suppliers
                    .all()
                    .single()
                    .partner.id,
            )
            assertEquals(
                survivorId,
                fx.debtors
                    .all()
                    .single()
                    .partner.id,
            )
            assertEquals(
                survivorId,
                partners.findByIdFollowingMerges(losingId)?.id,
                "the losing id must still resolve, to the survivor",
            )
        }
    }

    /**
     * `supplier` carries `UNIQUE (partner_id)`. Which creditor survives decides the creditor number
     * the DATEV export writes, so the merge refuses rather than picking one.
     */
    @Test
    fun `two parties that each carry a creditor role are refused`() {
        val ids =
            tx {
                val first = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
                val second = suppliers.createSupplier(name = "Metro AG", vatId = "DE999999999")
                first.party.id to second.party.id
            }
        val (survivorId, losingId) = ids

        val failure =
            assertFailsWith<PosException> {
                runBlocking { service().merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = null) }
            }
        assertEquals(PosErrorCode.PARTNER_MERGE_CREDITOR_CONFLICT, failure.code)

        tx {
            assertEquals(
                2,
                fx.suppliers
                    .all()
                    .count()
                    .toInt(),
                "a refused merge must leave both creditors standing",
            )
        }
        // JUnit5 reports a test whose body ends in assertFailsWith as skipped.
        Unit
    }

    /** E2E round 4, R4-11: this reached the database's unique index and came back as a 500. */
    @Test
    fun `two parties that each carry a debtor role are refused`() {
        val (survivorId, losingId) =
            tx {
                val first = debtors.createDebtor(seededShopId, name = "Muster Catering GmbH", vatId = null)
                val second = debtors.createDebtor(seededShopId, name = "Muster Catering", vatId = null)
                first.partnerId to second.partnerId
            }

        val failure =
            assertFailsWith<PosException> {
                runBlocking { service().merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = null) }
            }
        assertEquals(PosErrorCode.PARTNER_MERGE_DEBTOR_CONFLICT, failure.code)

        tx {
            assertEquals(
                2,
                fx.debtors
                    .all()
                    .count()
                    .toInt(),
                "a refused merge must leave both debtors standing",
            )
        }
        Unit
    }

    /**
     * Checks the end state only: after the refused merge neither the creditor role nor the debtor role
     * has moved. It passes on the old order too (the rollback undid the early creditor move); the
     * refusal-before-write order itself is pinned by `PartnerMergeBridgeOrderingTest`.
     */
    @Test
    fun `a debtor-role conflict moves nothing, the creditor role included`() {
        val (survivorId, losingId, creditorId) =
            tx {
                val survivor = debtors.createDebtor(seededShopId, name = "Metro AG", vatId = null)
                // The losing party carries both roles.
                val losingCreditor = suppliers.createSupplier(name = "Metro", vatId = "DE123456789")
                fx.debtors.insert {
                    this.shopId = seededShopId
                    this.partnerId = losingCreditor.partnerId
                }
                Triple(survivor.partnerId, losingCreditor.partnerId, losingCreditor.id)
            }

        val failure =
            assertFailsWith<PosException> {
                runBlocking { service().merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = null) }
            }
        assertEquals(PosErrorCode.PARTNER_MERGE_DEBTOR_CONFLICT, failure.code)

        tx {
            assertEquals(losingId, suppliers.findById(creditorId)?.partnerId, "the creditor role stays on the losing party")
            assertNull(partners.findById(losingId)?.mergedIntoPartnerId, "the losing party is not marked merged")
        }
        Unit
    }

    /** E2E round 4, R4-9: the audit row stored the acting employee's UUID as its employee number. */
    @Test
    fun `the audit row names the acting employee by number`() {
        val admin = seed.admin(employeeNumber = "M_R49", username = "merge_r49")
        val (survivorId, losingId) = mergeablePair()

        runBlocking { service().merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = admin.id.toString()) }

        assertEquals("M_R49", theMergeRow()["employee_number"] as String?)
    }

    @Test
    fun `bank accounts move to the survivor and the same IBAN is not stored twice`() {
        val ids =
            tx {
                val supplier = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
                suppliers.registerBankAccount(
                    supplier.partnerId,
                    "DE21500500009876543210",
                    bic = null,
                    invoiceId = null,
                )
                val debtor =
                    debtors.createDebtor(
                        seededShopId,
                        name = "Metro AG",
                        vatId = "DE123456789",
                    )
                // The same account, entered independently on the customer side.
                suppliers.registerBankAccount(debtor.partnerId, "DE21500500009876543210", bic = null, invoiceId = null)
                suppliers.registerBankAccount(debtor.partnerId, "DE02120300000000202051", bic = null, invoiceId = null)
                supplier.party.id to debtor.partnerId
            }
        val (survivorId, losingId) = ids

        runBlocking { service().merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = "emp-1") }

        tx {
            val ibans = suppliers.bankAccountsFor(listOf(survivorId))[survivorId].orEmpty().map { it.iban }
            assertEquals(
                listOf("DE02120300000000202051", "DE21500500009876543210"),
                ibans.sorted(),
                "the shared IBAN is one account, the other one moved",
            )
        }
    }

    @Test
    fun `a merge is written to the transaction audit log`() {
        val (survivorId, losingId) = mergeablePair()

        runBlocking { service().merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = "emp-1") }

        val row = theMergeRow()
        assertEquals("business_partner", row["entity_type"] as String?)
        assertEquals(survivorId.toString(), row["entity_id"] as String?)
        assertEquals("emp-1", row["employee_id"] as String?)
        val beforeState =
            requireNotNull(row["before_state"] as String?) { "the merge must record what it merged away" }
        assertTrue(
            beforeState.contains(losingId.toString()),
            "the entry must name the party that was merged away",
        )

        // `contains(losingId)` alone passes identically for JSON and for Kotlin map text, which
        // is how `serializeToJson`'s `Map<*, *>` branch went its whole life throwing on the star
        // projection and silently falling back to `obj.toString()` — so this column had NEVER
        // held JSON. Parse it: nothing weaker can tell `{"losingId":"42"}` from `{losingId=42}`.
        val parsed = Json.parseToJsonElement(beforeState).jsonObject
        assertEquals(losingId.toString(), parsed.getValue("losingId").jsonPrimitive.content)
    }

    /**
     * A merge is request-backed — its only caller is `PartnerRoutes`' POST /merge — so it was the
     * last audit writer reached from a route that still recorded a null trace id.
     *
     * This is the same class of row as the TSE queue's: master data with fiscal reach, which is why
     * `recordMerge`'s own KDoc says every merge is recorded. Asserted over the COLUMN rather than a
     * fake, because the id crosses `merge` → `recordMerge` → `logTransaction` → `repository.create`
     * → `trace_id`, and a break anywhere in that chain leaves a null column while every intermediate
     * signature still compiles.
     */
    @Test
    fun `a merge under a request records that request's trace id`() {
        val (survivorId, losingId) = mergeablePair()

        MDC.put(TRACE_ID_MDC_KEY, MERGE_TRACE)
        runBlocking { service().merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = "emp-1") }

        val row = theMergeRow()
        // Gate first: the trace assertion is vacuous unless this is the merge row.
        assertEquals(survivorId.toString(), row["entity_id"] as String?)
        assertEquals(MERGE_TRACE, row["trace_id"] as String?)
        assertTrue(
            (row["before_state"] as String?)?.contains(losingId.toString()) == true,
        )
    }

    /** The complement: nothing is fabricated when no request stands behind the merge. */
    @Test
    fun `a merge with no request behind it records no trace id`() {
        val (survivorId, losingId) = mergeablePair()

        runBlocking { service().merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = "emp-1") }

        val row = theMergeRow()
        assertEquals(survivorId.toString(), row["entity_id"] as String?)
        assertNull(row["trace_id"] as String?)
    }

    private companion object {
        const val MERGE_TRACE = "b4f7d2a9-16c3-4e58-8a71-0d9e3c6f2b48"
    }
}
