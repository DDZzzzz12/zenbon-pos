package org.example.project.features.debtor

import org.example.project.features.customer.domain.models.NewCustomer
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.features.debtor.domain.models.DebtorRecord
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.documents.partnerRow
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `debtor` table's own shape, written as rows (no repository writes a bare role row) and read back as records. */
@Tag("testdb")
class DebtorTableTest : AccountingScopeTest() {
    @Test
    fun `a debtor round-trips with its optional fields left null`() {
        val debtor = load(debtorRow(party("Musterfirma GmbH")))

        // Identity is read off the party; the role keeps only its own columns.
        assertEquals("Musterfirma GmbH", debtor.party.name)
        assertNull(debtor.debtorNo, "debtor_no starts null — the Steuerberater owns that namespace")
        assertNull(debtor.customerId, "a walk-in company needs no loyalty record")
        assertNull(debtor.party.vatId)
        assertTrue(debtor.isActive, "a new debtor is active")
    }

    @Test
    fun `debtor_no is optional but unique once set`() {
        val first = debtorRow(party("Erste GmbH"), debtorNo = "10247")
        val second = debtorRow(party("Zweite GmbH"))

        assertEquals(
            listOf("10247", null),
            listOf(first, second)
                .map { load(it) }
                .sortedBy { it.party.name }
                .map { it.debtorNo },
        )
    }

    @Test
    fun `a debtor can be linked to a loyalty customer`() {
        val customerId =
            tx {
                repository<CustomerRepository>()
                    .create(
                        NewCustomer(
                            "K-0001",
                            "Anna",
                            "Muster",
                            email = null,
                            phone = null,
                            notes = null,
                            marketingConsent = false,
                            dataProcessingConsent = true,
                        ),
                    ).id
            }

        val debtor = load(debtorRow(party("Anna Muster"), customerId = customerId))

        assertEquals(customerId, debtor.customerId)
    }

    /**
     * The party a role row points at, and now the only place its identity lives. `partner_id` is non-null, so no
     * debtor row here can stand on its own.
     */
    private fun party(name: String): Long = seed.partnerRow(shopId, name, createdAt = currentTimeStamp())

    private fun debtorRow(
        partnerId: Long,
        debtorNo: String? = null,
        customerId: UUID? = null,
    ): Long =
        seed.rows.insert(
            "debtor",
            "shop_id" to shopId,
            "partner_id" to partnerId,
            "debtor_no" to debtorNo,
            "customer_id" to customerId,
            "created_at" to currentTimeStamp(),
        )

    private fun load(id: Long): DebtorRecord = checkNotNull(tx { repository<DebtorRepository>().findById(id) })
}
