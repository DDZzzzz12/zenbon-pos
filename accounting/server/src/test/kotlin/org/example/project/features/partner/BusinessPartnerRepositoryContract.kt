package org.example.project.features.partner

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.utils.TaxNumberFormat
import org.example.project.db.DatabaseEngine
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.features.partner.domain.models.PartnerRoleFlags
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.supplier.AccountingTestRows
import org.example.project.features.supplier.data.repository.SupplierRepositoryImpl
import org.example.project.features.supplier.data.service.normalizeSupplierName
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [BusinessPartnerRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the accounting schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it. Parties are created through [BusinessPartnerRepository.create]
 * (the one write path for `business_partner`), creditor roles through [SupplierRepository], debtor rows through
 * [AccountingTestRows].
 */
abstract class BusinessPartnerRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: BusinessPartnerRepository
    private lateinit var suppliers: SupplierRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = BusinessPartnerRepositoryImpl(engine) { now }
        suppliers = SupplierRepositoryImpl(engine, { now }, repository)
        write { AccountingTestRows.shop(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun party(
        name: String,
        vatId: String? = null,
        shopId: Long = 1L,
    ): BusinessPartnerRecord = write { repository.create(NewBusinessPartner(shopId, name, vatId = vatId)) }

    /** Sets the merge pointer by hand, so the reads are tested independently of [BusinessPartnerRepository.markMerged]. */
    private fun pointAt(
        loserId: Long,
        survivorId: Long,
    ) = write { engine.driver.execute(null, "UPDATE business_partner SET merged_into_partner_id = $survivorId WHERE id = $loserId", 0) }

    @Test
    fun `create stores the party canonical and returns the stored row`() {
        val stored =
            write {
                repository.create(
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
                )
            }

        assertEquals("Müller & Söhne GmbH", stored.name)
        assertEquals("Müller & Söhne Handels GmbH", stored.legalName)
        assertEquals("DE123456789", stored.vatId)
        assertEquals(TaxNumberFormat.canonical("12/345/67890"), stored.taxNumber)
        assertEquals(normalizeSupplierName("Müller & Söhne GmbH"), stored.normalizedName)
        assertEquals("Hauptstraße 1", stored.street)
        assertEquals("10115", stored.zip)
        assertEquals("Berlin", stored.city)
        assertEquals("DE", stored.country)
        assertEquals("info@mueller.de", stored.email)
        assertEquals("+49 30 1234", stored.phone)
        assertEquals(1L, stored.shopId)
        assertNull(stored.mergedIntoPartnerId)
        assertTrue(stored.isActive)
        assertEquals(now, stored.createdAt)
        assertNull(stored.updatedAt)
        assertEquals(stored, write { repository.findById(stored.id) })
    }

    @Test
    fun `create stores a blank VAT id and tax number as null`() {
        val stored = write { repository.create(NewBusinessPartner(1L, "Blank", vatId = "  ", taxNumber = " / ")) }

        assertNull(stored.vatId)
        assertNull(stored.taxNumber)
    }

    @Test
    fun `create trims the name and every optional field and stores a blank one as null`() {
        val stored =
            write {
                repository.create(
                    NewBusinessPartner(
                        shopId = 1L,
                        name = "  Metro AG  ",
                        legalName = "  Metro Handels AG ",
                        vatId = null,
                        taxNumber = null,
                        street = "   ",
                        zip = " 10115 ",
                        city = "",
                        country = " DE",
                        email = " info@metro.de ",
                        phone = "\t",
                    ),
                )
            }

        assertEquals("Metro AG", stored.name)
        assertEquals("Metro Handels AG", stored.legalName)
        assertNull(stored.street)
        assertEquals("10115", stored.zip)
        assertNull(stored.city)
        assertEquals("DE", stored.country)
        assertEquals("info@metro.de", stored.email)
        assertNull(stored.phone)
        assertEquals(normalizeSupplierName("Metro AG"), stored.normalizedName)
    }

    @Test
    fun `updateIdentity trims the name and every optional field and stores a blank one as null`() {
        val stored = party("Old")

        write {
            repository.updateIdentity(
                stored.id,
                PartnerIdentityChange(" New Name ", "", null, null, " Str 2 ", "  ", " Hamburg ", "", " a@b.de", "040 "),
            )
        }

        val updated = write { repository.findById(stored.id) }!!
        assertEquals("New Name", updated.name)
        assertNull(updated.legalName)
        assertEquals("Str 2", updated.street)
        assertNull(updated.zip)
        assertEquals("Hamburg", updated.city)
        assertNull(updated.country)
        assertEquals("a@b.de", updated.email)
        assertEquals("040", updated.phone)
        assertEquals(normalizeSupplierName("New Name"), updated.normalizedName)
    }

    @Test
    fun `updateIdentity changes exactly the identity columns and stamps updated_at`() {
        val stored = party("Old Name GmbH", vatId = "DE111111111")
        now = LocalDateTime.parse("2026-07-03T10:00:00")

        write {
            repository.updateIdentity(
                stored.id,
                PartnerIdentityChange("New Name AG", "New Legal", " de 999 999 999 ", "1/2/3", "Str 2", "20095", "Hamburg", "DE", "a@b.de", "040"),
            )
        }

        assertEquals(
            stored.copy(
                name = "New Name AG",
                legalName = "New Legal",
                vatId = "DE999999999",
                taxNumber = "123",
                street = "Str 2",
                zip = "20095",
                city = "Hamburg",
                country = "DE",
                email = "a@b.de",
                phone = "040",
                normalizedName = normalizeSupplierName("New Name AG"),
                updatedAt = now,
            ),
            write { repository.findById(stored.id) },
        )
    }

    @Test
    fun `updateIdentity stores a blank VAT id and tax number as null and touches no other party`() {
        val stored = party("Edited", vatId = "DE111111111")
        val bystander = party("Bystander", vatId = "DE222222222")

        write { repository.updateIdentity(stored.id, PartnerIdentityChange("Edited", null, " ", " / ", null, null, null, null, null, null)) }

        val updated = write { repository.findById(stored.id) }!!
        assertNull(updated.vatId)
        assertNull(updated.taxNumber)
        assertEquals(bystander, write { repository.findById(bystander.id) })
    }

    @Test
    fun `findById returns the row, merged or not, and null for an unknown id`() {
        val survivor = party("Metro AG", vatId = "DE123456789")
        val loser = party("Metro")
        pointAt(loser.id, survivor.id)

        assertEquals(survivor, write { repository.findById(survivor.id) })
        assertEquals(survivor.id, write { repository.findById(loser.id) }?.mergedIntoPartnerId)
        assertNull(write { repository.findById(999_999) })
    }

    @Test
    fun `findByIdFollowingMerges follows one and two hops and answers null for an unknown id`() {
        val survivor = party("Survivor")
        val middle = party("Middle")
        val first = party("First")
        pointAt(middle.id, survivor.id)
        pointAt(first.id, middle.id)

        assertEquals(survivor.id, write { repository.findByIdFollowingMerges(survivor.id) }?.id)
        assertEquals(survivor.id, write { repository.findByIdFollowingMerges(middle.id) }?.id)
        assertEquals(survivor.id, write { repository.findByIdFollowingMerges(first.id) }?.id)
        assertNull(write { repository.findByIdFollowingMerges(999_999) })
    }

    @Test
    fun `findByIdFollowingMerges stops on a cycle after 16 hops`() {
        val a = party("A")
        val b = party("B")
        pointAt(a.id, b.id)
        pointAt(b.id, a.id)

        // 16 hops from A along A→B→A… end on A (an even number of hops).
        assertEquals(a.id, write { repository.findByIdFollowingMerges(a.id) }?.id)
        assertEquals(b.id, write { repository.findByIdFollowingMerges(b.id) }?.id)
    }

    @Test
    fun `duplicate groups put the VAT group first and do not repeat a fully grouped name group`() {
        val vat1 = party("Metro AG", vatId = "DE123456789")
        val vat2 = party("Metro", vatId = "DE 123 456 789")
        val name1 = party("Muster GmbH")
        val name2 = party("Muster")
        party("Lonely")

        val groups = write { repository.findDuplicateGroups(limit = 10) }

        assertEquals(listOf("DE123456789", "muster"), groups.map { it.key })
        assertEquals(listOf(vat1.id, vat2.id), groups[0].partners.map { it.id })
        assertEquals(listOf(name1.id, name2.id), groups[1].partners.map { it.id })
    }

    @Test
    fun `a name group whose members also share a VAT id is not reported twice`() {
        party("Metro AG", vatId = "DE123456789")
        party("Metro", vatId = "DE123456789")

        val groups = write { repository.findDuplicateGroups(limit = 10) }

        assertEquals(listOf("DE123456789"), groups.map { it.key })
    }

    @Test
    fun `merged parties are excluded from duplicate groups and limit counts groups`() {
        val survivor = party("Metro", vatId = "DE123456789")
        val loser = party("Metro", vatId = "DE123456789")
        pointAt(loser.id, survivor.id)
        party("Alpha")
        party("Alpha")
        party("Beta")
        party("Beta")
        party("Beta")

        val all = write { repository.findDuplicateGroups(limit = 10) }
        val one = write { repository.findDuplicateGroups(limit = 1) }

        assertEquals(listOf("alpha", "beta"), all.map { it.key })
        assertEquals(3, all[1].partners.size, "a group is never cut by the limit")
        assertEquals(listOf("alpha"), one.map { it.key })
    }

    @Test
    fun `listLiveByShop is in id order and leaves out merged parties and other shops`() {
        write { AccountingTestRows.shop(engine, shopId = 2) }
        val first = party("Zeta")
        val other = party("Other shop", shopId = 2)
        val merged = party("Merged")
        val second = party("Alpha")
        pointAt(merged.id, first.id)

        assertEquals(listOf(first.id, second.id), write { repository.listLiveByShop(1L) }.map { it.id })
        assertEquals(listOf(other.id), write { repository.listLiveByShop(2L) }.map { it.id })
    }

    @Test
    fun `markMerged sets the pointer and stamps updated_at`() {
        val survivor = party("Survivor")
        val loser = party("Loser")
        now = LocalDateTime.parse("2026-07-02T09:30:00")

        write { repository.markMerged(losingId = loser.id, survivorId = survivor.id) }

        val stored = write { repository.findById(loser.id) }!!
        assertEquals(survivor.id, stored.mergedIntoPartnerId)
        assertEquals(LocalDateTime.parse("2026-07-02T09:30:00"), stored.updatedAt)
        assertNull(write { repository.findById(survivor.id) }!!.updatedAt, "the survivor is not touched")
    }

    @Test
    fun `roleFlagsFor reports creditor-only, debtor-only, both and neither`() {
        val creditorOnly = party("Creditor")
        val debtorOnly = party("Debtor")
        val both = party("Both")
        val neither = party("Neither")
        write {
            suppliers.createCreditorRole(creditorOnly.id, isProvisional = false)
            suppliers.createCreditorRole(both.id, isProvisional = false)
            AccountingTestRows.debtor(engine, debtorOnly.id)
            AccountingTestRows.debtor(engine, both.id)
        }

        val flags = write { repository.roleFlagsFor(listOf(creditorOnly.id, debtorOnly.id, both.id, neither.id)) }

        assertEquals(
            mapOf(
                creditorOnly.id to PartnerRoleFlags(hasCreditorRole = true, hasDebtorRole = false),
                debtorOnly.id to PartnerRoleFlags(hasCreditorRole = false, hasDebtorRole = true),
                both.id to PartnerRoleFlags(hasCreditorRole = true, hasDebtorRole = true),
                neither.id to PartnerRoleFlags.NONE,
            ),
            flags,
        )
        assertEquals(emptyMap(), write { repository.roleFlagsFor(emptyList()) })
    }

    @Test
    fun `roleFlagsFor chunks more than 500 ids`() {
        val both = party("Both")
        write {
            suppliers.createCreditorRole(both.id, isProvisional = false)
            AccountingTestRows.debtor(engine, both.id)
        }
        val ids = (100_000L until 101_200L).toList() + both.id

        val flags = write { repository.roleFlagsFor(ids) }

        assertEquals(ids.size, flags.size)
        assertEquals(PartnerRoleFlags(hasCreditorRole = true, hasDebtorRole = true), flags[both.id])
    }
}
