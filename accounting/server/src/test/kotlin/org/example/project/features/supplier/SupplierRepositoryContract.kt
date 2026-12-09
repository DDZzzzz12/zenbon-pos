package org.example.project.features.supplier

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.utils.TaxNumberFormat
import org.example.project.db.DatabaseEngine
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.supplier.data.repository.SupplierRepositoryImpl
import org.example.project.features.supplier.data.service.normalizeSupplierName
import org.example.project.features.supplier.domain.models.NewSupplier
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.features.supplier.domain.models.SupplierRoleChange
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.features.supplier.domain.repository.SupplierSort
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [SupplierRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the accounting schema per test through [newEngine]. Every call runs inside the engine's own write
 * transaction, as the services run it. Role-less parties are created through [BusinessPartnerRepository] (the
 * party write path; its own contract covers the canonicalisation of `create` and `updateIdentity`).
 */
abstract class SupplierRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: SupplierRepository
    private lateinit var partners: BusinessPartnerRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")
    private val yearStart = LocalDateTime.parse("2026-01-01T00:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        partners = BusinessPartnerRepositoryImpl(engine) { now }
        repository = SupplierRepositoryImpl(engine, { now }, partners)
        write { AccountingTestRows.shop(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun supplier(
        name: String,
        vatId: String? = null,
        creditorNo: String? = null,
        provisional: Boolean = false,
    ): SupplierRecord =
        write { repository.create(NewSupplier(NewBusinessPartner(1L, name, vatId = vatId), isProvisional = provisional, creditorNo = creditorNo)) }

    private fun party(
        name: String,
        vatId: String? = null,
        taxNumber: String? = null,
    ): BusinessPartnerRecord = write { partners.create(NewBusinessPartner(1L, name, vatId = vatId, taxNumber = taxNumber)) }

    private fun merge(
        loserId: Long,
        survivorId: Long,
    ) = write { engine.driver.execute(null, "UPDATE business_partner SET merged_into_partner_id = $survivorId WHERE id = $loserId", 0) }

    private fun deactivate(supplier: SupplierRecord) =
        write {
            repository.updateRole(
                supplier.id,
                SupplierRoleChange(null, null, null, null, null, null, null, isActive = false, isProvisional = supplier.isProvisional),
            )
        }

    private fun invoice(
        supplierId: Long,
        open: String? = null,
        due: String? = null,
        gross: String? = null,
    ): Long = write { AccountingTestRows.invoice(engine, supplierId, open, due, gross) }

    private fun list(
        sort: SupplierSort,
        ascending: Boolean = true,
        ytdSince: LocalDateTime? = null,
        limit: Int = 200,
        offset: Long = 0,
        provisionalOnly: Boolean = false,
        search: String? = null,
    ): List<String> = write { repository.list(provisionalOnly, search, sort, ascending, ytdSince, limit, offset) }.map { it.party.name }

    @Test
    fun `create stores the party canonical and the role fields and returns the stored row`() {
        val stored =
            write {
                repository.create(
                    NewSupplier(
                        party =
                            NewBusinessPartner(
                                shopId = 1L,
                                name = "Müller & Söhne GmbH",
                                legalName = "Müller & Söhne Handels GmbH",
                                vatId = " de 123 456 789 ",
                                taxNumber = "12/345/67890",
                                street = "Hauptstraße 1",
                                zip = "10115",
                                city = "Berlin",
                                country = "DE",
                                email = "info@mueller.de",
                                phone = "+49 30 1234",
                            ),
                        isProvisional = true,
                        creditorNo = "70001",
                        sepaCreditorId = "DE98ZZZ09999999999",
                        defaultAccountNo = "3400",
                        defaultBuCode = "9",
                        defaultCostCenter = "KST1",
                        paymentTermsDays = 14,
                        notes = "via Messe",
                    ),
                )
            }

        val party = stored.party
        assertEquals("Müller & Söhne GmbH", party.name)
        assertEquals("Müller & Söhne Handels GmbH", party.legalName)
        assertEquals("DE123456789", party.vatId)
        assertEquals(TaxNumberFormat.canonical("12/345/67890"), party.taxNumber)
        assertEquals(normalizeSupplierName("Müller & Söhne GmbH"), party.normalizedName)
        assertEquals("Hauptstraße 1", party.street)
        assertEquals("+49 30 1234", party.phone)
        assertEquals(1L, party.shopId)
        assertNull(party.mergedIntoPartnerId)
        assertTrue(party.isActive)
        assertEquals(now, party.createdAt)
        assertNull(party.updatedAt)
        assertEquals(party.id, stored.partnerId)
        assertEquals("70001", stored.creditorNo)
        assertEquals("DE98ZZZ09999999999", stored.sepaCreditorId)
        assertEquals("3400", stored.defaultAccountNo)
        assertEquals("9", stored.defaultBuCode)
        assertEquals("KST1", stored.defaultCostCenter)
        assertEquals(14, stored.paymentTermsDays)
        assertEquals("via Messe", stored.notes)
        assertTrue(stored.isProvisional)
        assertTrue(stored.isActive)
        assertEquals(now, stored.createdAt)
        assertNull(stored.updatedAt)
        assertEquals(stored, write { repository.findById(stored.id) })
    }

    @Test
    fun `a blank VAT id and tax number are stored as null`() {
        val stored = write { repository.create(NewSupplier(NewBusinessPartner(1L, "Blank", vatId = "  ", taxNumber = " / "))) }

        assertNull(stored.party.vatId)
        assertNull(stored.party.taxNumber)
    }

    @Test
    fun `createCreditorRole on an existing party leaves the party's identity untouched`() {
        val created = party("Metro AG", vatId = "DE 111 222 333", taxNumber = "99/888")
        now = LocalDateTime.parse("2026-07-02T09:00:00")

        val role = write { repository.createCreditorRole(created.id, isProvisional = true) }

        assertEquals(created, role.party)
        assertEquals("DE111222333", created.vatId)
        assertEquals("99888", created.taxNumber)
        assertTrue(role.isProvisional)
        assertNull(role.creditorNo)
        assertEquals(now, role.createdAt)
        assertEquals(role, write { repository.creditorRoleFor(created.id) })
        val roleLess = party("Role-less")
        assertNull(write { repository.creditorRoleFor(roleLess.id) })
    }

    @Test
    fun `findById of an unknown id is null`() {
        assertNull(write { repository.findById(9_999L) })
    }

    @Test
    fun `findByVatId ignores spacing, is null for blank, and picks the lowest supplier id`() {
        val first = supplier("First", vatId = "DE123456789")
        supplier("Second", vatId = "de 123 456 789")

        assertEquals(first.id, write { repository.findByVatId(" de 1234 56789") }?.id)
        assertNull(write { repository.findByVatId(null) })
        assertNull(write { repository.findByVatId("   ") })
        assertNull(write { repository.findByVatId("DE000000000") })
    }

    @Test
    fun `findPartner prefers a party with a creditor role, then the lowest id`() {
        party("Role-less", vatId = "DE123456789")
        val second = party("Creditor two", vatId = "DE123456789")
        val third = party("Creditor three", vatId = "DE123456789")
        write { repository.createCreditorRole(third.id, isProvisional = false) }
        write { repository.createCreditorRole(second.id, isProvisional = false) }

        assertEquals(second.id, write { repository.findPartner("de 123456789", null, null) }?.id)
    }

    @Test
    fun `findPartner without any creditor role picks the lowest id`() {
        val first = party("One", vatId = "DE123456789")
        party("Two", vatId = "DE123456789")

        assertEquals(first.id, write { repository.findPartner("DE123456789", null, null) }?.id)
    }

    @Test
    fun `findPartner applies the creditor preference on the tax number rung`() {
        party("Role-less", taxNumber = "12/345/67890")
        val creditor = party("Creditor", taxNumber = "1234567890")
        write { repository.createCreditorRole(creditor.id, isProvisional = false) }

        assertEquals(creditor.id, write { repository.findPartner(null, "12 345 67890", null) }?.id)
    }

    @Test
    fun `findPartner applies the creditor preference on the normalized name rung`() {
        party("Metro AG")
        val creditor = party("METRO GmbH")
        write { repository.createCreditorRole(creditor.id, isProvisional = false) }

        assertEquals(creditor.id, write { repository.findPartner(null, null, "metro") }?.id)
    }

    @Test
    fun `findPartner tries the rungs in order and is null when nothing matches`() {
        val byVat = party("Alpha", vatId = "DE123456789")
        val byTax = party("Beta", taxNumber = "555")

        assertEquals(byVat.id, write { repository.findPartner("DE123456789", "555", "Beta") }?.id)
        assertEquals(byTax.id, write { repository.findPartner("DE000000000", "555", "Alpha") }?.id)
        assertNull(write { repository.findPartner(null, null, null) })
        assertNull(write { repository.findPartner(" ", " ", " ") })
        assertNull(write { repository.findPartner("DE000000000", "000", "Gamma") })
    }

    @Test
    fun `findPartner never returns a merged party`() {
        val loser = party("Loser", vatId = "DE123456789", taxNumber = "777")
        write { repository.createCreditorRole(loser.id, isProvisional = false) }
        val survivor = party("Survivor", vatId = "DE123456789")
        merge(loser.id, survivor.id)

        assertEquals(survivor.id, write { repository.findPartner("DE123456789", null, null) }?.id)
        assertNull(write { repository.findPartner(null, "777", null) })
        assertNull(write { repository.findPartner(null, null, "Loser") })
    }

    @Test
    fun `findPartnerByIban returns the first account's party and null when that party is merged`() {
        val owner = party("Owner")
        write { repository.registerBankAccount(owner.id, "DE89370400440532013000", null, null) }
        assertEquals(owner.id, write { repository.findPartnerByIban("DE89370400440532013000") }?.id)
        assertNull(write { repository.findPartnerByIban(null) })
        assertNull(write { repository.findPartnerByIban(" ") })
        assertNull(write { repository.findPartnerByIban("DE02120300000000202051") })

        val other = party("Other")
        write { repository.registerBankAccount(other.id, "DE89370400440532013000", null, null) }
        merge(owner.id, other.id)

        assertNull(write { repository.findPartnerByIban("DE89370400440532013000") })
    }

    @Test
    fun `an identity edit through the party repository leaves the creditor role untouched`() {
        val stored = supplier("Old Name GmbH", vatId = "DE111111111", creditorNo = "70001")
        now = LocalDateTime.parse("2026-07-03T10:00:00")

        write {
            partners.updateIdentity(
                stored.partnerId,
                PartnerIdentityChange("New Name AG", null, "DE999999999", null, null, null, null, null, null, null),
            )
        }

        val updated = write { repository.findById(stored.id) }!!
        assertEquals("New Name AG", updated.party.name)
        assertEquals(now, updated.party.updatedAt)
        assertEquals(stored.copy(party = updated.party), updated, "only the party changes; the role row is not written")
    }

    @Test
    fun `updateRole changes exactly the role columns and stamps updated_at`() {
        val stored = supplier("Role", provisional = true)
        now = LocalDateTime.parse("2026-07-03T10:00:00")

        write {
            repository.updateRole(
                stored.id,
                SupplierRoleChange("70002", "DE98ZZZ09999999999", "3400", "9", "KST", 30, "note", isActive = false, isProvisional = false),
            )
        }

        val updated = write { repository.findById(stored.id) }!!
        assertEquals(
            stored.copy(
                creditorNo = "70002",
                sepaCreditorId = "DE98ZZZ09999999999",
                defaultAccountNo = "3400",
                defaultBuCode = "9",
                defaultCostCenter = "KST",
                paymentTermsDays = 30,
                notes = "note",
                isActive = false,
                isProvisional = false,
                updatedAt = now,
            ),
            updated,
        )
    }

    @Test
    fun `list filters active and provisional suppliers and searches name, VAT id and creditor no`() {
        supplier("Alpha GmbH")
        supplier("Beta", provisional = true)
        deactivate(supplier("Gamma"))
        supplier("Delta", creditorNo = "70042")
        supplier("Epsilon", vatId = "DE555555555")

        assertEquals(listOf("Alpha GmbH", "Beta", "Delta", "Epsilon"), list(SupplierSort.NAME))
        assertEquals(listOf("Beta"), list(SupplierSort.NAME, provisionalOnly = true))
        assertEquals(listOf("Alpha GmbH"), list(SupplierSort.NAME, search = "alpha"))
        assertEquals(listOf("Alpha GmbH"), list(SupplierSort.NAME, search = " ALPHA "))
        assertEquals(listOf("Delta"), list(SupplierSort.NAME, search = "7004"))
        assertEquals(listOf("Epsilon"), list(SupplierSort.NAME, search = "de5555"))
        assertEquals(listOf("Alpha GmbH", "Beta", "Delta", "Epsilon"), list(SupplierSort.NAME, search = "   "))
        assertEquals(emptyList(), list(SupplierSort.NAME, search = "gamma"))

        assertEquals(4L, write { repository.count() })
        assertEquals(1L, write { repository.count(provisionalOnly = true) })
        assertEquals(1L, write { repository.count(search = "ALPHA") })
        assertEquals(4L, write { repository.count(search = " ") })
        assertEquals(0L, write { repository.count(provisionalOnly = true, search = "alpha") })
    }

    @Test
    fun `list pages with limit and offset`() {
        listOf("A", "B", "C", "D", "E").forEach { supplier(it) }

        assertEquals(listOf("B", "C"), list(SupplierSort.NAME, limit = 2, offset = 1))
        assertEquals(listOf("D", "C"), list(SupplierSort.NAME, ascending = false, limit = 2, offset = 1))
    }

    @Test
    fun `null VAT ids sort last ascending and first descending`() {
        supplier("A", vatId = "DE222222222")
        supplier("B")
        supplier("C", vatId = "DE111111111")

        assertEquals(listOf("C", "A", "B"), list(SupplierSort.VAT_ID))
        assertEquals(listOf("B", "A", "C"), list(SupplierSort.VAT_ID, ascending = false))
    }

    @Test
    fun `null creditor numbers sort last ascending and first descending`() {
        supplier("A", creditorNo = "70002")
        supplier("B")
        supplier("C", creditorNo = "70001")

        assertEquals(listOf("C", "A", "B"), list(SupplierSort.CREDITOR_NO))
        assertEquals(listOf("B", "A", "C"), list(SupplierSort.CREDITOR_NO, ascending = false))
    }

    @Test
    fun `equal sort keys are ordered by id in the sort's direction`() {
        val first = supplier("Same", vatId = "DE111111111", creditorNo = "1")
        val second = supplier("Same", vatId = "DE111111111", creditorNo = "1")
        val ids = listOf(first.id, second.id)

        for (sort in listOf(SupplierSort.NAME, SupplierSort.VAT_ID, SupplierSort.CREDITOR_NO, SupplierSort.STATUS)) {
            assertEquals(ids, write { repository.list(sort = sort) }.map { it.id }, "$sort ascending")
            assertEquals(ids.reversed(), write { repository.list(sort = sort, ascending = false) }.map { it.id }, "$sort descending")
        }
    }

    @Test
    fun `status sorts confirmed before provisional ascending`() {
        supplier("A", provisional = true)
        supplier("B")

        assertEquals(listOf("B", "A"), list(SupplierSort.STATUS))
        assertEquals(listOf("A", "B"), list(SupplierSort.STATUS, ascending = false))
    }

    @Test
    fun `open total sorts before paging, ties by name then id`() {
        val charlie = supplier("Charlie")
        val bravo = supplier("Bravo")
        val alpha = supplier("Alpha")
        supplier("Delta")
        invoice(charlie.id, open = "50.00")
        invoice(bravo.id, open = "10.00")
        invoice(alpha.id, open = "4.00")
        invoice(alpha.id, open = "6.00")

        val ascending = listOf("Delta", "Alpha", "Bravo", "Charlie")
        val descending = listOf("Charlie", "Alpha", "Bravo", "Delta")
        assertEquals(ascending, list(SupplierSort.OPEN_TOTAL))
        assertEquals(descending, list(SupplierSort.OPEN_TOTAL, ascending = false))
        assertEquals(ascending, list(SupplierSort.OPEN_TOTAL, limit = 2) + list(SupplierSort.OPEN_TOTAL, limit = 2, offset = 2))
        assertEquals(
            descending,
            list(SupplierSort.OPEN_TOTAL, ascending = false, limit = 2) + list(SupplierSort.OPEN_TOTAL, ascending = false, limit = 2, offset = 2),
        )
        assertEquals(listOf("Alpha"), list(SupplierSort.OPEN_TOTAL, search = "alp"))
    }

    @Test
    fun `open total ties on an equal name fall back to id`() {
        val first = supplier("Same")
        val second = supplier("Same")
        invoice(first.id, open = "5.00")
        invoice(second.id, open = "5.00")

        assertEquals(listOf(first.id, second.id), write { repository.list(sort = SupplierSort.OPEN_TOTAL) }.map { it.id })
        assertEquals(listOf(first.id, second.id), write { repository.list(sort = SupplierSort.OPEN_TOTAL, ascending = false) }.map { it.id })
    }

    @Test
    fun `ytd spend sorts the same way and falls back to name without a boundary`() {
        val charlie = supplier("Charlie")
        val bravo = supplier("Bravo")
        val alpha = supplier("Alpha")
        supplier("Delta")
        write {
            AccountingTestRows.allocation(engine, AccountingTestRows.invoice(engine, charlie.id), "50.00", yearStart)
            AccountingTestRows.allocation(engine, AccountingTestRows.invoice(engine, bravo.id), "10.00", yearStart)
            AccountingTestRows.allocation(engine, AccountingTestRows.invoice(engine, alpha.id), "10.00", yearStart)
        }

        assertEquals(listOf("Delta", "Alpha", "Bravo", "Charlie"), list(SupplierSort.YTD_SPEND, ytdSince = yearStart))
        assertEquals(listOf("Charlie", "Alpha", "Bravo", "Delta"), list(SupplierSort.YTD_SPEND, ascending = false, ytdSince = yearStart))
        assertEquals(listOf("Alpha", "Bravo"), list(SupplierSort.YTD_SPEND, ytdSince = yearStart, limit = 2, offset = 1))
        assertEquals(listOf("Alpha", "Bravo", "Charlie", "Delta"), list(SupplierSort.YTD_SPEND))
        assertEquals(listOf("Delta", "Charlie", "Bravo", "Alpha"), list(SupplierSort.YTD_SPEND, ascending = false))
    }

    @Test
    fun `open total sums exactly`() {
        val owed = supplier("Owed")
        repeat(3) { invoice(owed.id, open = "33.3333") }

        assertEquals(mapOf(owed.id to BigDecimal("99.9999")), write { repository.openTotalsFor(listOf(owed.id)) })
    }

    @Test
    fun `open total follows the residual cascade and skips paid invoices and other suppliers`() {
        val owed = supplier("Owed")
        val other = supplier("Other")
        val settled = supplier("Settled")
        invoice(owed.id, open = "10.00", due = "99.00", gross = "99.00")
        invoice(owed.id, open = "0", due = "5.00", gross = "5.00")
        invoice(owed.id, open = "-3.00", due = "5.00")
        invoice(owed.id, due = "7.00", gross = "99.00")
        invoice(owed.id, due = "0", gross = "9.00")
        invoice(owed.id, due = "-2.00", gross = "9.00")
        invoice(owed.id, gross = "4.00")
        invoice(owed.id, gross = "0")
        invoice(owed.id)
        write {
            AccountingTestRows.booking(engine, AccountingTestRows.invoice(engine, owed.id, openAmount = "100.00"), paidAt = yearStart)
            AccountingTestRows.booking(engine, AccountingTestRows.invoice(engine, owed.id, openAmount = "6.00"), paidAt = null)
        }
        invoice(other.id, open = "1000.00")
        invoice(settled.id, open = "0")
        invoice(settled.id, gross = "-1.00")

        val totals = write { repository.openTotalsFor(listOf(owed.id, settled.id)) }

        assertEquals(mapOf(owed.id to BigDecimal("27.0000")), totals)
    }

    @Test
    fun `ytd window includes since, excludes earlier and non-invoice allocations`() {
        val payee = supplier("Payee")
        val other = supplier("Other")
        write {
            val inv = AccountingTestRows.invoice(engine, payee.id)
            AccountingTestRows.allocation(engine, inv, "5.0000", yearStart)
            AccountingTestRows.allocation(engine, inv, "7.0000", LocalDateTime.parse("2025-12-31T23:59:59"))
            AccountingTestRows.allocation(engine, inv, "3.0001", LocalDateTime.parse("2026-02-01T12:00:00"))
            AccountingTestRows.allocation(engine, inv, "11.0000", LocalDateTime.parse("2026-02-01T12:00:00"), targetKind = "SALES_INVOICE")
            AccountingTestRows.allocation(engine, AccountingTestRows.invoice(engine, other.id), "1.0000", yearStart)
        }

        assertEquals(mapOf(payee.id to BigDecimal("8.0001")), write { repository.ytdSpendFor(listOf(payee.id), yearStart) })
        assertEquals(emptyMap(), write { repository.ytdSpendFor(emptyList(), yearStart) })
    }

    @Test
    fun `registering an IBAN twice keeps one row per party`() {
        val first = party("First")
        val second = party("Second")
        val iban = "DE89370400440532013000"

        write { repository.registerBankAccount(first.id, iban, null, 10L) }
        write { repository.registerBankAccount(first.id, iban, "COBADEFFXXX", 20L) }
        write { repository.registerBankAccount(first.id, "  ", null, 30L) }
        write { repository.registerBankAccount(second.id, iban, null, 40L) }

        val accounts = write { repository.bankAccountsFor(listOf(first.id, second.id)) }
        val firstAccounts = accounts.getValue(first.id)
        assertEquals(1, firstAccounts.size)
        assertEquals(iban, firstAccounts.single().iban)
        assertNull(firstAccounts.single().bic)
        assertEquals(10L, firstAccounts.single().firstSeenOnInvoiceId)
        assertFalse(firstAccounts.single().verified)
        assertEquals(listOf(iban), accounts.getValue(second.id).map { it.iban })
    }

    @Test
    fun `knowsIban is an exact match scoped by party`() {
        val owner = party("Owner")
        val stranger = party("Stranger")
        write { repository.registerBankAccount(owner.id, "DE89370400440532013000", null, null) }

        assertTrue(write { repository.knowsIban(owner.id, "DE89370400440532013000") })
        assertFalse(write { repository.knowsIban(stranger.id, "DE89370400440532013000") })
        assertFalse(write { repository.knowsIban(owner.id, null) })
        assertFalse(write { repository.knowsIban(owner.id, " ") })
        assertFalse(write { repository.knowsIban(owner.id, "DE02120300000000202051") })
    }

    @Test
    fun `bankAccountsFor lists each party's accounts in id order`() {
        val owner = party("Owner")
        val empty = party("Empty")
        write { repository.registerBankAccount(owner.id, "DE89370400440532013000", null, null) }
        write { repository.registerBankAccount(owner.id, "AT611904300234573201", null, null) }

        val accounts = write { repository.bankAccountsFor(listOf(owner.id, empty.id)) }

        assertEquals(listOf("DE89370400440532013000", "AT611904300234573201"), accounts.getValue(owner.id).map { it.iban })
        assertFalse(empty.id in accounts)
        assertEquals(emptyMap(), write { repository.bankAccountsFor(emptyList()) })
    }

    @Test
    fun `creditorRolesFor keys the roles by partner id`() {
        val withRole = supplier("With role")
        val without = party("Without")

        assertEquals(mapOf(withRole.partnerId to withRole), write { repository.creditorRolesFor(listOf(withRole.partnerId, without.id)) })
    }

    @Test
    fun `aggregates and batched lookups chunk more than 500 ids`() {
        val owed = supplier("Owed")
        invoice(owed.id, open = "12.50")
        write { AccountingTestRows.allocation(engine, AccountingTestRows.invoice(engine, owed.id), "2.50", yearStart) }
        val ids = (100_000L until 101_200L).toList() + owed.id

        assertEquals(mapOf(owed.id to BigDecimal("12.5000")), write { repository.openTotalsFor(ids) })
        assertEquals(mapOf(owed.id to BigDecimal("2.5000")), write { repository.ytdSpendFor(ids, yearStart) })
        assertEquals(setOf(owed.partnerId), write { repository.creditorRolesFor(ids + owed.partnerId) }.keys)
    }

    @Test
    fun `moving bank accounts drops what the survivor already holds`() {
        val survivor = party("Survivor")
        val loser = party("Loser")
        val bystander = party("Bystander")
        write {
            repository.registerBankAccount(survivor.id, "DE89370400440532013000", null, null)
            repository.registerBankAccount(loser.id, "DE89370400440532013000", "COBADEFFXXX", 7L)
            repository.registerBankAccount(loser.id, "DE02120300000000202051", "BYLADEM1001", 8L)
            repository.registerBankAccount(bystander.id, "DE02120300000000202051", null, null)
        }

        write { repository.moveBankAccounts(fromPartnerId = loser.id, toPartnerId = survivor.id) }

        val accounts = write { repository.bankAccountsFor(listOf(survivor.id, loser.id, bystander.id)) }
        val held = accounts.getValue(survivor.id)
        assertEquals(listOf("DE89370400440532013000", "DE02120300000000202051"), held.map { it.iban })
        assertNull(held[0].bic, "the survivor's own copy of the shared IBAN is the one kept")
        assertEquals("BYLADEM1001", held[1].bic)
        assertEquals(8L, held[1].firstSeenOnInvoiceId)
        assertFalse(loser.id in accounts, "nothing is left under the losing party")
        assertEquals(listOf("DE02120300000000202051"), accounts.getValue(bystander.id).map { it.iban }, "other parties are untouched")
    }

    @Test
    fun `movePartner re-points the role`() {
        val role = supplier("Metro AG", creditorNo = "70001")
        val survivor = party("Metro Deutschland")
        now = LocalDateTime.parse("2026-07-03T12:00:00")

        write { repository.movePartner(supplierId = role.id, partnerId = survivor.id) }

        val moved = write { repository.findById(role.id) }!!
        assertEquals(survivor.id, moved.partnerId)
        assertEquals(survivor.id, moved.party.id)
        assertEquals("70001", moved.creditorNo)
        assertEquals(LocalDateTime.parse("2026-07-03T12:00:00"), moved.updatedAt)
        assertEquals(role.id, write { repository.creditorRoleFor(survivor.id) }?.id)
        assertNull(write { repository.creditorRoleFor(role.partnerId) })
    }

    @Test
    fun `firstShopId is the lowest shop id`() {
        write { AccountingTestRows.shop(engine, shopId = 7) }

        assertEquals(1L, write { repository.firstShopId() })
    }
}
