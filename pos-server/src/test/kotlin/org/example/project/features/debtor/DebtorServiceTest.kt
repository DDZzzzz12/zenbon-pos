package org.example.project.features.debtor

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.debtor.DebtorDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.debtor.data.service.DebtorServiceImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.documents.salesInvoiceRow
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The rules this slice adds on top of the repository: what may be created, what a number collision
 * costs, and why a debtor an invoice points at cannot be deleted.
 */
@Tag("testdb")
class DebtorServiceTest : AccountingScopeTest() {
    private fun service() = DebtorServiceImpl(repository(), repository(), repository())

    private fun debtorCount(): Long = db.sql.long("SELECT COUNT(*) FROM debtor")

    private fun create(
        name: String = "Musterfirma GmbH",
        debtorNo: String? = null,
        vatId: String? = null,
    ) = runBlocking {
        service().create(
            DebtorDto.CreateRequestDto(name = name, debtorNo = debtorNo, vatId = vatId),
        )
    }

    @Test
    fun `a blank name is rejected before anything is written`() {
        val error = assertFailsWith<PosException> { create(name = "   ") }

        assertEquals(PosErrorCode.VALIDATION_FAILED, error.code)
        assertEquals(HttpStatusCode.BadRequest, error.httpStatus)
        assertEquals(0L, debtorCount(), "nothing was written")
    }

    @Test
    fun `a debtor number is never handed to a second debtor`() {
        create(name = "Erste GmbH", debtorNo = "10247")

        val error = assertFailsWith<PosException> { create(name = "Zweite GmbH", debtorNo = "10247") }

        assertEquals(PosErrorCode.DEBTOR_NUMBER_TAKEN, error.code)
        assertEquals(HttpStatusCode.Conflict, error.httpStatus)
    }

    @Test
    fun `a VAT id collides regardless of spacing and case`() {
        create(name = "Erste GmbH", vatId = "DE123456789")

        val error = assertFailsWith<PosException> { create(name = "Zweite GmbH", vatId = "de 123 456 789") }

        assertEquals(PosErrorCode.DEBTOR_VAT_ID_TAKEN, error.code)
    }

    @Test
    fun `keeping a debtor's own number while editing is not a collision`() {
        val created = create(name = "Erste GmbH", debtorNo = "10247", vatId = "DE123456789")

        val updated =
            runBlocking {
                service().update(
                    created.id,
                    DebtorDto.UpdateRequestDto(
                        name = "Erste Handels GmbH",
                        debtorNo = "10247",
                        vatId = "DE123456789",
                    ),
                )
            }

        assertEquals("Erste Handels GmbH", updated.name, "an unchanged number must not block a rename")
        assertEquals("10247", updated.debtorNo)
    }

    @Test
    fun `deactivating removes a debtor from the active list but keeps the row`() {
        val created = create(name = "Ehemalig GmbH")

        runBlocking {
            service().update(
                created.id,
                DebtorDto.UpdateRequestDto(name = created.name, isActive = false),
            )
        }

        val active = runBlocking { service().list(activeOnly = true, search = null, limit = 50, offset = 0) }
        val all = runBlocking { service().list(activeOnly = false, search = null, limit = 50, offset = 0) }

        assertTrue(active.items.none { it.id == created.id }, "deactivated debtors leave the active list")
        assertNotNull(all.items.firstOrNull { it.id == created.id }, "but the row is kept")
        assertEquals(1L, all.total)
    }

    @Test
    fun `an unreferenced debtor can be deleted outright`() {
        val created = create(name = "Tippfehler GmbH")

        runBlocking { service().delete(created.id) }

        val error = assertFailsWith<PosException> { runBlocking { service().get(created.id) } }
        assertEquals(HttpStatusCode.NotFound, error.httpStatus)
    }

    @Test
    fun `a debtor an invoice points at is refused, and survives the refusal`() {
        val created = create(name = "Rechnungsempfänger GmbH")
        linkInvoiceTo(created.id)

        val error = assertFailsWith<PosException> { runBlocking { service().delete(created.id) } }

        assertEquals(PosErrorCode.DEBTOR_IN_USE, error.code)
        assertEquals(HttpStatusCode.Conflict, error.httpStatus)
        assertEquals(1L, db.sql.long("SELECT COUNT(*) FROM debtor WHERE id = ?", created.id), "a refused delete must leave the row alone")
        assertEquals(1L, runBlocking { service().get(created.id) }.salesInvoiceCount)
    }

    /** Attaches a draft sales invoice of the shop to [debtorId] (the delete guard counts invoices pointing at it). */
    private fun linkInvoiceTo(debtorId: Long) {
        seed.salesInvoiceRow(shopId, invoiceNumber = null, status = "DRAFT", debtorId = debtorId, buyerName = "Rechnungsempfänger GmbH")
    }
}
