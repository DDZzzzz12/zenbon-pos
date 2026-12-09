package org.example.project.features.debtor

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference
import org.example.project.core.utils.TaxNumberFormat
import org.example.project.db.DatabaseEngine
import org.example.project.features.debtor.data.repository.DebtorRepositoryImpl
import org.example.project.features.debtor.domain.models.DebtorRecord
import org.example.project.features.debtor.domain.models.DebtorRoleChange
import org.example.project.features.debtor.domain.models.NewDebtor
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.supplier.AccountingTestRows
import org.example.project.features.supplier.data.service.normalizeSupplierName
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [DebtorRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database with the
 * accounting schema per test through [newEngine]. Every call runs inside the engine's own write transaction, as
 * the services run it. Debtors are created through [DebtorRepository.create], whose party half goes through
 * [BusinessPartnerRepository] (the one canonicalisation); sales invoices through [AccountingTestRows].
 */
abstract class DebtorRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var partners: BusinessPartnerRepository
    private lateinit var repository: DebtorRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        partners = BusinessPartnerRepositoryImpl(engine) { now }
        repository = DebtorRepositoryImpl(engine, { now }, partners)
        write { AccountingTestRows.shop(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    @Suppress("LongParameterList")
    private fun debtor(
        name: String,
        vatId: String? = null,
        city: String? = null,
        debtorNo: String? = null,
        shopId: Long = 1L,
    ): DebtorRecord =
        write {
            repository.create(
                NewDebtor(party = NewBusinessPartner(shopId = shopId, name = name, vatId = vatId, city = city), debtorNo = debtorNo),
            )
        }

    private fun deactivate(debtor: DebtorRecord) {
        write { engine.driver.execute(null, "UPDATE debtor SET is_active = FALSE WHERE id = ${debtor.id}", 0) }
    }

    private fun partyCount(): Long =
        write {
            engine.driver
                .executeQuery(
                    identifier = null,
                    sql = "SELECT COUNT(*) FROM business_partner",
                    mapper = { cursor -> QueryResult.Value(cursor.next().value.let { cursor.getLong(0)!! }) },
                    parameters = 0,
                ).value
        }

    @Test
    fun `create stores the party canonical and the role fields and returns the stored row`() {
        val stored =
            write {
                repository.create(
                    NewDebtor(
                        party =
                            NewBusinessPartner(
                                shopId = 1L,
                                name = "  Müller & Söhne GmbH ",
                                legalName = " ",
                                vatId = " de 123 456 789 ",
                                taxNumber = "12/345/67890",
                                street = "Hauptstraße 1",
                                zip = " 10115 ",
                                city = "Berlin",
                                country = "DE",
                                email = "info@mueller.de",
                                phone = "",
                            ),
                        debtorNo = " 10247 ",
                        paymentTermsDays = 14,
                        defaultRevenueAccountNo = " 8400 ",
                        defaultBuCode = " ",
                        einvoiceFormat = EInvoiceFormatPreference.ZUGFERD,
                        notes = "Stammkunde",
                    ),
                )
            }

        assertEquals("Müller & Söhne GmbH", stored.party.name)
        assertNull(stored.party.legalName)
        assertEquals("DE123456789", stored.party.vatId)
        assertEquals(TaxNumberFormat.canonical("12/345/67890"), stored.party.taxNumber)
        assertEquals(normalizeSupplierName("Müller & Söhne GmbH"), stored.party.normalizedName)
        assertEquals("10115", stored.party.zip)
        assertNull(stored.party.phone)
        assertEquals(1L, stored.party.shopId)
        assertEquals(stored.party.id, stored.partnerId)
        assertEquals(1L, stored.shopId)
        assertEquals("10247", stored.debtorNo)
        assertEquals(14, stored.paymentTermsDays)
        assertEquals("8400", stored.defaultRevenueAccountNo)
        assertNull(stored.defaultBuCode)
        assertEquals(EInvoiceFormatPreference.ZUGFERD, stored.einvoiceFormat)
        assertEquals("Stammkunde", stored.notes)
        assertNull(stored.customerId)
        assertTrue(stored.isActive)
        assertEquals(now, stored.createdAt)
        assertNull(stored.updatedAt)
        assertEquals(stored, write { repository.findById(stored.id) })
    }

    @Test
    fun `create defaults the e-invoice format to NONE and stores blank notes as null`() {
        val stored = write { repository.create(NewDebtor(party = NewBusinessPartner(1L, "Plain"), notes = "  ")) }

        assertEquals(EInvoiceFormatPreference.NONE, stored.einvoiceFormat)
        assertNull(stored.notes)
        assertNull(stored.debtorNo)
        assertNull(stored.paymentTermsDays)
    }

    @Test
    fun `create refuses a blank name and writes nothing`() {
        assertFailsWith<IllegalArgumentException> { debtor("   ") }

        assertEquals(0L, partyCount(), "no orphan party is left behind")
    }

    @Test
    fun `create always makes a new party, even when one with the VAT id exists`() {
        val existing = write { partners.create(NewBusinessPartner(1L, "Metro AG", vatId = "DE123456789")) }

        val created = debtor("Metro AG", vatId = "DE 123 456 789")

        assertNotEquals(existing.id, created.partnerId)
        assertEquals(2L, partyCount())
    }

    @Test
    fun `findById of an unknown id is null`() {
        assertNull(write { repository.findById(4711L) })
    }

    @Test
    fun `findByVatId ignores spacing and case, is null for blank, and picks the lowest debtor id`() {
        val first = debtor("Erste GmbH", vatId = "DE111111111")
        debtor("Zweite GmbH", vatId = "DE111111111")
        debtor("Andere GmbH", vatId = "DE222222222")

        assertEquals(first.id, write { repository.findByVatId(" de 111 111 111 ") }?.id)
        assertNull(write { repository.findByVatId("  ") })
        assertNull(write { repository.findByVatId(null) })
        assertNull(write { repository.findByVatId("DE999999999") })
    }

    @Test
    fun `findByDebtorNo trims, is null for blank, and picks the lowest debtor id`() {
        val first = debtor("Erste GmbH", debtorNo = "10001")
        debtor("Zweite GmbH", debtorNo = "10001")

        assertEquals(first.id, write { repository.findByDebtorNo(" 10001 ") }?.id)
        assertNull(write { repository.findByDebtorNo(" ") })
        assertNull(write { repository.findByDebtorNo(null) })
        assertTrue(write { repository.debtorNoIsTaken("10001") })
        assertFalse(write { repository.debtorNoIsTaken("10002") })
    }

    @Test
    fun `listActive lists the active debtors by name, then id`() {
        val b1 = debtor("Beta")
        val a = debtor("Alpha")
        val b2 = debtor("Beta")
        deactivate(debtor("Aaron"))

        assertEquals(listOf(a.id, b1.id, b2.id), write { repository.listActive() }.map { it.id })
    }

    @Test
    fun `list filters active debtors and searches name, city, VAT id and debtor no, blank meaning none`() {
        val metro = debtor("Metro AG", vatId = "DE123456789", city = "Düsseldorf", debtorNo = "10001")
        val cafe = debtor("Café Süd", city = "München", debtorNo = "10002")
        val inactive = debtor("Altkunde KG", city = "Berlin")
        deactivate(inactive)

        fun ids(
            activeOnly: Boolean,
            search: String?,
        ) = write { repository.list(activeOnly = activeOnly, search = search, limit = 200, offset = 0) }.map { it.id }

        fun count(
            activeOnly: Boolean,
            search: String?,
        ) = write { repository.count(activeOnly = activeOnly, search = search) }

        assertEquals(listOf(inactive.id, cafe.id, metro.id), ids(false, null))
        assertEquals(listOf(cafe.id, metro.id), ids(true, null))
        assertEquals(listOf(inactive.id, cafe.id, metro.id), ids(false, "   "), "a blank search is no filter")
        assertEquals(listOf(metro.id), ids(false, "METRO"))
        assertEquals(listOf(cafe.id), ids(false, "nchen"), "city is searched")
        assertEquals(listOf(metro.id), ids(false, "de1234"), "VAT id is searched")
        assertEquals(listOf(cafe.id), ids(false, "10002"), "debtor no is searched")
        assertEquals(listOf(inactive.id), ids(false, "berlin"))
        assertEquals(emptyList(), ids(true, "berlin"))

        assertEquals(3L, count(false, null))
        assertEquals(2L, count(true, null))
        assertEquals(3L, count(false, " "))
        assertEquals(1L, count(false, "metro"))
        assertEquals(0L, count(true, "berlin"))
    }

    @Test
    fun `list orders by name, then id, and pages with limit and offset`() {
        val g1 = debtor("Gleich KG")
        val a = debtor("Anfang AG")
        val g2 = debtor("Gleich KG")
        val z = debtor("Zuletzt GmbH")

        assertEquals(listOf(a.id, g1.id, g2.id, z.id), write { repository.list(false, null, 200, 0) }.map { it.id })
        assertEquals(listOf(g1.id, g2.id), write { repository.list(false, null, 2, 1) }.map { it.id })
        assertEquals(4L, write { repository.count(false, null) })
    }

    @Test
    fun `findByPartnerId finds the one role on a party`() {
        val role = debtor("Metro AG")
        val bare = write { partners.create(NewBusinessPartner(1L, "Bare")) }

        assertEquals(role, write { repository.findByPartnerId(role.partnerId) })
        assertNull(write { repository.findByPartnerId(bare.id) })
    }

    @Test
    fun `debtorRolesFor keys the roles by partner id and chunks more than 500 ids`() {
        val withRole = debtor("With role", debtorNo = "10001")
        val other = debtor("Other", debtorNo = "10002")
        val without = write { partners.create(NewBusinessPartner(1L, "Without")) }
        val ids = (100_000L until 101_200L).toList() + withRole.partnerId + without.id + other.partnerId

        val roles = write { repository.debtorRolesFor(ids) }

        assertEquals(mapOf(withRole.partnerId to withRole, other.partnerId to other), roles)
        assertEquals(emptyMap(), write { repository.debtorRolesFor(emptyList()) })
    }

    @Test
    fun `movePartner re-points the role and stamps updated_at`() {
        val role = debtor("Metro AG", debtorNo = "10001")
        val survivor = write { partners.create(NewBusinessPartner(1L, "Metro Deutschland")) }
        now = LocalDateTime.parse("2026-07-03T12:00:00")

        write { repository.movePartner(debtorId = role.id, partnerId = survivor.id) }

        val moved = write { repository.findById(role.id) }!!
        assertEquals(survivor.id, moved.partnerId)
        assertEquals(survivor, moved.party)
        assertEquals("10001", moved.debtorNo)
        assertEquals(LocalDateTime.parse("2026-07-03T12:00:00"), moved.updatedAt)
        assertEquals(role.id, write { repository.findByPartnerId(survivor.id) }?.id)
        assertNull(write { repository.findByPartnerId(role.partnerId) })
    }

    @Test
    fun `update changes exactly the party identity and the role columns and stamps both updated_at`() {
        val edited = debtor("Metro AG", vatId = "DE123456789", city = "Düsseldorf", debtorNo = "10001")
        val bystander = debtor("Bystander GmbH", vatId = "DE987654321", debtorNo = "10002")
        now = LocalDateTime.parse("2026-07-05T09:30:00")

        write {
            repository.update(
                id = edited.id,
                identity =
                    PartnerIdentityChange(
                        name = " Metro Deutschland GmbH ",
                        legalName = "Metro Deutschland Handels GmbH",
                        vatId = "de 111 222 333",
                        taxNumber = " ",
                        street = "Neue Str. 2",
                        zip = "40235",
                        city = " ",
                        country = "DE",
                        email = "ar@metro.de",
                        phone = "+49 211",
                    ),
                role =
                    DebtorRoleChange(
                        debtorNo = " 10009 ",
                        paymentTermsDays = 30,
                        defaultRevenueAccountNo = "8300",
                        defaultBuCode = " 9 ",
                        notes = "  ",
                        isActive = false,
                        einvoiceFormat = EInvoiceFormatPreference.ZUGFERD,
                    ),
            )
        }

        val stored = write { repository.findById(edited.id) }!!
        assertEquals("Metro Deutschland GmbH", stored.party.name)
        assertEquals(normalizeSupplierName("Metro Deutschland GmbH"), stored.party.normalizedName)
        assertEquals("Metro Deutschland Handels GmbH", stored.party.legalName)
        assertEquals("DE111222333", stored.party.vatId)
        assertNull(stored.party.taxNumber)
        assertEquals("Neue Str. 2", stored.party.street)
        assertNull(stored.party.city)
        assertEquals(now, stored.party.updatedAt)
        assertEquals(edited.party.createdAt, stored.party.createdAt)
        assertEquals("10009", stored.debtorNo)
        assertEquals(30, stored.paymentTermsDays)
        assertEquals("8300", stored.defaultRevenueAccountNo)
        assertEquals("9", stored.defaultBuCode)
        assertNull(stored.notes)
        assertFalse(stored.isActive)
        assertEquals(EInvoiceFormatPreference.ZUGFERD, stored.einvoiceFormat)
        assertEquals(now, stored.updatedAt)
        assertEquals(edited.createdAt, stored.createdAt)
        assertEquals(edited.partnerId, stored.partnerId)
        assertEquals(edited.shopId, stored.shopId)
        assertEquals(bystander, write { repository.findById(bystander.id) }, "other debtors and their parties are untouched")
    }

    @Test
    fun `update refuses a blank name`() {
        val edited = debtor("Metro AG")

        assertFailsWith<IllegalArgumentException> {
            write {
                repository.update(
                    edited.id,
                    PartnerIdentityChange(" ", null, null, null, null, null, null, null, null, null),
                    DebtorRoleChange(null, null, null, null, null, true, EInvoiceFormatPreference.NONE),
                )
            }
        }
        assertEquals(edited, write { repository.findById(edited.id) })
    }

    @Test
    fun `salesInvoiceCount counts every invoice of the debtor, cancelled ones included`() {
        val counted = debtor("Counted GmbH")
        val other = debtor("Other GmbH")
        write {
            AccountingTestRows.salesInvoice(engine, status = "ISSUED", debtorId = counted.id)
            AccountingTestRows.salesInvoice(engine, status = "CANCELLED", debtorId = counted.id)
            AccountingTestRows.salesInvoice(engine, status = "DRAFT", debtorId = counted.id)
            AccountingTestRows.salesInvoice(engine, status = "ISSUED", debtorId = other.id)
            AccountingTestRows.salesInvoice(engine, status = "ISSUED", debtorId = null)
        }

        assertEquals(3L, write { repository.salesInvoiceCount(counted.id) })
        assertEquals(0L, write { repository.salesInvoiceCount(4711L) })
    }

    @Test
    fun `delete removes the role and keeps its party`() {
        val gone = debtor("Gone GmbH")
        val kept = debtor("Kept GmbH")

        write { repository.delete(gone.id) }

        assertNull(write { repository.findById(gone.id) })
        assertEquals(kept, write { repository.findById(kept.id) })
        assertEquals(gone.party, write { partners.findById(gone.partnerId) })
    }
}
