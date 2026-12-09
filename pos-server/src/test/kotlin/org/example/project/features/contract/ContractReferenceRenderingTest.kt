package org.example.project.features.contract

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.contract.ContractDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.contract.domain.service.ContractService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.fx
import org.example.project.testutils.seed.documents.documentRow
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * How a contract renders the supplier, document and invoice it points at, and which error wins when
 * a reference is unknown. Characterised on the Exposed implementation before the contract tables
 * moved to `:platform-db`; the service is resolved from the running application's Koin so the same
 * file runs unchanged afterwards.
 *
 * Every assertion reads in its own transaction (see `ContractServiceTest`).
 */
@Tag("testdb")
@DisplayName("Contract reference rendering")
class ContractReferenceRenderingTest {
    private lateinit var db: TestDbScope

    private fun bind(scope: TestDbScope) {
        db = scope
    }

    private fun service() = GlobalContext.get().get<ContractService>()

    private fun setup(scope: TestDbScope) {
        db = scope
        scope.seed.shop()
        scope.seed.manager()
    }

    private fun request(
        supplierId: Long? = null,
        documentId: Long? = null,
    ) = ContractDto.CreateRequestDto(
        name = "Strom",
        interval = "MONTHLY",
        dueDay = 1,
        startDate = "2026-01-01",
        supplierId = supplierId,
        documentId = documentId,
    )

    private fun updateOf(
        supplierId: Long? = null,
        documentId: Long? = null,
    ) = ContractDto.UpdateRequestDto(
        name = "Strom",
        interval = "MONTHLY",
        dueDay = 1,
        startDate = "2026-01-01",
        supplierId = supplierId,
        documentId = documentId,
    )

    private fun seedSupplier(name: String): Long {
        val shop = db.seed.firstShop().shopId
        val party =
            db.fx.partners.insert {
                this.shopId = shop
                this.name = name
                normalizedName = name.lowercase()
            }
        return db.fx.suppliers
            .insert { this.partnerId = party.id }
            .id
    }

    private fun seedDocument(): Long =
        db.seed.documentRow(
            filename = "vertrag.pdf",
            uploadedBy = db.seed.employeeByUsername("manager").id,
            fileType = "CONTRACT",
            filePath = "/tmp/test/vertrag.pdf",
            fileSize = 1024L,
            uploadedAt = currentTimeStamp(),
            contentHash = "hash-vertrag",
            mediaType = "application/pdf",
        )

    private fun seedContract(): Long {
        val shop = db.seed.firstShop().shopId
        return db.fx.contracts
            .insert {
                this.shopId = shop
                name = "Miete"
                interval = "MONTHLY"
                dueDay = 1
                startDate = currentTimeStamp()
            }.id
    }

    private fun seedInstalment(
        contractId: Long,
        day: Int,
    ): Long =
        db.fx.instalments
            .insert {
                this.contractId = contractId
                dueDate = kotlinx.datetime.LocalDateTime(2026, 6, day, 0, 0)
                expectedAmount = BigDecimal("100.0000")
            }.id

    private fun linkInvoice(
        instalmentId: Long,
        number: String?,
    ): Long {
        val invoice =
            db.fx.invoices.insert {
                invoiceNumber = number
                createdAt = currentTimeStamp()
            }
        db.fx.instalments.update(instalmentId) { invoiceId = invoice.id }
        return invoice.id
    }

    @Test
    fun `the supplier name comes from the party and the document id from the column`() {
        testDbApp(setupData = { setup(it) }) { _, _ ->
            val supplierId = seedSupplier("Stadtwerke Musterstadt")
            val documentId = seedDocument()

            val created = runBlocking { service().create(request(supplierId, documentId)) }
            assertEquals(supplierId, created.supplierId)
            assertEquals("Stadtwerke Musterstadt", created.supplierName)
            assertEquals(documentId, created.documentId)

            val fetched = runBlocking { service().get(created.id) }
            assertEquals(supplierId, fetched.supplierId)
            assertEquals("Stadtwerke Musterstadt", fetched.supplierName)
            assertEquals(documentId, fetched.documentId)

            val listed = runBlocking { service().list(includeInactive = true, search = null) }.items.single { it.id == created.id }
            assertEquals(supplierId, listed.supplierId)
            assertEquals("Stadtwerke Musterstadt", listed.supplierName)
            assertEquals(documentId, listed.documentId)
        }
    }

    @Test
    fun `an instalment renders its invoice id and number, and none when unlinked`() {
        testDbApp(setupData = { setup(it) }) { _, _ ->
            val contractId = seedContract()
            val linked = seedInstalment(contractId, 1)
            val unlinked = seedInstalment(contractId, 2)
            val noNumber = seedInstalment(contractId, 3)
            val invoiceId = linkInvoice(linked, "RE-2026-0042")
            val numberlessInvoiceId = linkInvoice(noNumber, null)

            val items = runBlocking { service().instalments(contractId) }.items.associateBy { it.id }

            assertEquals(invoiceId, items.getValue(linked).invoiceId)
            assertEquals("RE-2026-0042", items.getValue(linked).invoiceNumber)
            assertNull(items.getValue(unlinked).invoiceId)
            assertNull(items.getValue(unlinked).invoiceNumber)
            assertEquals(numberlessInvoiceId, items.getValue(noNumber).invoiceId)
            assertNull(items.getValue(noNumber).invoiceNumber)
        }
    }

    @Test
    fun `an unknown supplier or document is a 400`() {
        testDbApp(setupData = { setup(it) }) { _, _ ->
            val supplier = assertFailsWith<PosException> { runBlocking { service().create(request(supplierId = 999_999)) } }
            assertEquals(400, supplier.httpStatus.value)
            assertEquals("Unknown supplierId 999999", supplier.message)

            val document = assertFailsWith<PosException> { runBlocking { service().create(request(documentId = 999_999)) } }
            assertEquals(400, document.httpStatus.value)
            assertEquals("Unknown documentId 999999", document.message)
        }
    }

    @Test
    fun `updating an unknown contract is a 404 even with an unknown supplier`() {
        testDbApp(setupData = { setup(it) }) { _, _ ->
            val failure =
                assertFailsWith<PosException> { runBlocking { service().update(999_999, updateOf(supplierId = 999_999)) } }
            assertEquals(404, failure.httpStatus.value)
            assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, failure.code)
        }
    }

    @Test
    fun `a contract without supplier or document renders null references`() {
        testDbApp(setupData = { setup(it) }) { _, _ ->
            val created = runBlocking { service().create(request()) }
            val fetched = runBlocking { service().get(created.id) }
            val listed = runBlocking { service().list(includeInactive = true, search = null) }.items.single { it.id == created.id }

            for (dto in listOf(created, fetched, listed)) {
                assertNull(dto.supplierId)
                assertNull(dto.supplierName)
                assertNull(dto.documentId)
            }
        }
    }

    @Test
    fun `updating a known contract with an unknown supplier or document is a 400`() {
        testDbApp(setupData = { setup(it) }) { _, _ ->
            val id = runBlocking { service().create(request()) }.id

            val supplier = assertFailsWith<PosException> { runBlocking { service().update(id, updateOf(supplierId = 999_999)) } }
            assertEquals(400, supplier.httpStatus.value)
            assertEquals("Unknown supplierId 999999", supplier.message)

            val document = assertFailsWith<PosException> { runBlocking { service().update(id, updateOf(documentId = 888_888)) } }
            assertEquals(400, document.httpStatus.value)
            assertEquals("Unknown documentId 888888", document.message)
        }
    }

    @Test
    fun `with both an unknown supplier and an unknown document the supplier error wins`() {
        testDbApp(setupData = { setup(it) }) { _, _ ->
            val id = runBlocking { service().create(request()) }.id

            val onCreate =
                assertFailsWith<PosException> { runBlocking { service().create(request(supplierId = 999_999, documentId = 888_888)) } }
            assertEquals("Unknown supplierId 999999", onCreate.message)

            val onUpdate =
                assertFailsWith<PosException> { runBlocking { service().update(id, updateOf(999_999, 888_888)) } }
            assertEquals(400, onUpdate.httpStatus.value)
            assertEquals("Unknown supplierId 999999", onUpdate.message)
        }
    }
}
