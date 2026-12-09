package org.example.project.features.partner

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.partner.DatevStammdatenExportDto.StammdatenIssueCode
import org.example.project.core.domain.dto.partner.DatevStammdatenExportDto.StammdatenRole
import org.example.project.core.domain.enums.datev.Kontenrahmen
import org.example.project.core.utils.datev.DatevAccountMappingDefaults
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.export.datevstammdaten.DatevStammdatenColumns
import org.example.project.export.datevstammdaten.model.StammdatenAccount
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.partner.data.service.BusinessPartnerServiceImpl
import org.example.project.features.partner.data.service.DatevStammdatenExportServiceImpl
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.DbDebtor
import org.example.project.testutils.seed.accounting.DbPartner
import org.example.project.testutils.seed.accounting.createDebtor
import org.example.project.testutils.seed.accounting.createSupplier
import org.example.project.testutils.seed.accounting.datevSetting
import org.example.project.testutils.seed.accounting.withCreditorNo
import org.example.project.testutils.seed.transactionAuditService
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Parties → DATEV Personenkonten.
 *
 * The requirement the business-partner model exists for is field 232, `Verknüpftes OPOS-Konto`: a
 * company we both buy from and sell to has two accounts in DATEV's one-row-per-Personenkonto format
 * and cannot be one row, so what stops the advisor reconciling two unrelated-looking rows by hand is
 * each row naming the other. It is asserted here **by value and in both directions** — a link
 * written on only one side would still leave one of the two rows anonymous, which is the failure the
 * whole task is about.
 *
 * Most assertions run against the [StammdatenAccount] list the resolver produces rather than the
 * bytes: that list is where every rule lives, and reading field 232 out of a 254-column CSV proves
 * the same thing more slowly. One test does decode the file, so the two cannot drift apart.
 */
@Tag("testdb")
@DisplayName("DATEV Debitoren-/Kreditorenstamm export")
class DatevStammdatenExportTest : AccountingScopeTest() {
    private val suppliers by lazy { repository<SupplierRepository>() }
    private val debtors by lazy { repository<DebtorRepository>() }
    private val partners by lazy { BusinessPartnerRepositoryImpl(repository<DatabaseEngine>(), ::currentTimeStamp) }

    private fun service() =
        DatevStammdatenExportServiceImpl(
            shops = repository<ShopInfoRepository>(),
            partners = partners,
            suppliers = suppliers,
            debtors = debtors,
            configManager = ShopConfigurationManager,
            tx = repository<Transactor>(),
        )

    /**
     * Seeds what the DATEV header needs and the caller may not supply: Berater-/Mandantennummer, and
     * the account mapping the Sachkontenrahmen is read from.
     */
    private fun seedDatevConfig() {
        val shopId = seededShopId
        seed.datevSetting(
            shopId,
            ConfigKey.DATEV_XML_CONFIG,
            buildJsonObject {
                put("enabled", true)
                put("consultantNumber", "12345")
                put("clientNumber", "67890")
            },
        )
        val mapping = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR03, nonCashPaymentTypes = emptyList())
        seed.datevSetting(shopId, ConfigKey.DATEV_ACCOUNT_MAPPING, Json.encodeToJsonElement(mapping).jsonObject)
    }

    /**
     * Every party of the shop with its roles attached — the same shape the service loads, built here
     * so the resolver can be exercised without the file assembly in the way.
     */
    private fun allPartyRoles(): List<DatevStammdatenExportServiceImpl.PartyRoles> {
        val parties = partners.listLiveByShop(seededShopId)
        val ids = parties.map { it.id }
        val creditors = suppliers.creditorRolesFor(ids)
        val banks = suppliers.bankAccountsFor(ids)
        val debtorRoles =
            debtors
                .list(limit = Int.MAX_VALUE)
                .groupBy({ it.partnerId }, { DatevStammdatenExportServiceImpl.PartyRoles.DebtorRole(it.debtorNo) })
        return parties.map { party ->
            DatevStammdatenExportServiceImpl.PartyRoles(
                partner = party,
                creditor = creditors[party.id],
                debtors = debtorRoles[party.id].orEmpty(),
                firstBankAccount = banks[party.id]?.firstOrNull(),
            )
        }
    }

    private fun resolveAll() = DatevStammdatenExportServiceImpl.resolve(allPartyRoles())

    /**
     * Adds a debtor role to an existing party.
     *
     * Deliberately not `DebtorRepositoryImpl.create`: that always creates a **new** party, because a
     * customer typed in by hand is a new company until somebody says otherwise. The both-roles case
     * is reached either by a merge — see the merged-away test — or, as here, by attaching the role
     * directly, which is what the merge itself does.
     */
    private fun addDebtorRole(
        party: DbPartner,
        debtorNo: String?,
    ): DbDebtor =
        fx.debtors.insert {
            this.partnerId = party.id
            this.shopId = seededShopId
            this.debtorNo = debtorNo
        }

    @Test
    fun `a party with only a creditor role becomes one row keyed on its creditor number`() {
        val resolution =
            tx {
                suppliers.withCreditorNo(suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789"), "70001")
                resolveAll()
            }

        val account = resolution.accounts.single()
        assertEquals("70001", account.konto, "Konto comes from the role, not from the party")
        assertEquals("Metro AG", account.name)
        assertNull(account.verknuepftesOposKonto, "there is no other account to link to")
        assertTrue(resolution.skipped.isEmpty())
    }

    /**
     * The whole point. Two rows, each carrying the *other* account in field 232.
     *
     * Asserted by value in both directions on purpose: a resolver that wrote the link on the Kreditor
     * row only would still pass a test that merely counted rows or checked "a link exists", and the
     * advisor would then find the Debitor row sitting there unattached — exactly the reconciliation
     * by hand this export exists to remove.
     */
    @Test
    fun `a party with both roles produces two rows that name each other in field 232`() {
        val resolution =
            tx {
                val supplier = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
                suppliers.withCreditorNo(supplier, "70001")
                addDebtorRole(fx.partners[supplier.partnerId], debtorNo = "10001")
                resolveAll()
            }

        assertEquals(1, tx { fx.partners.all().count() }, "both roles are on one party")
        val byKonto = resolution.accounts.associateBy { it.konto }
        assertEquals(setOf("10001", "70001"), byKonto.keys)
        assertEquals("10001", byKonto.getValue("70001").verknuepftesOposKonto, "Kreditor names the Debitor")
        assertEquals("70001", byKonto.getValue("10001").verknuepftesOposKonto, "Debitor names the Kreditor")
    }

    @Test
    fun `a creditor with no creditor number is left out and reported`() {
        val resolution =
            tx {
                suppliers.createSupplier(name = "Unnumbered GmbH", vatId = "DE111111111")
                resolveAll()
            }

        assertTrue(resolution.accounts.isEmpty(), "no row may be invented for a missing Konto")
        val skipped = resolution.skipped.single()
        assertEquals(StammdatenIssueCode.MISSING_ACCOUNT_NUMBER, skipped.code)
        assertEquals(StammdatenRole.KREDITOR, skipped.role)
        assertEquals("Unnumbered GmbH", skipped.partnerName)
        assertNull(skipped.konto)
    }

    /**
     * Rule 4's other half: an unnumbered counterpart means **no** link on either row. A field 232
     * pointing at a Personenkonto that is not in the file sends the advisor after an account that
     * does not exist — worse than admitting we do not know.
     */
    @Test
    fun `when the debtor role has no number the creditor row is written without a link`() {
        val resolution =
            tx {
                val supplier = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
                suppliers.withCreditorNo(supplier, "70001")
                addDebtorRole(fx.partners[supplier.partnerId], debtorNo = null)
                resolveAll()
            }

        val account = resolution.accounts.single()
        assertEquals("70001", account.konto)
        assertNull(account.verknuepftesOposKonto, "the counterpart account is not in the file")
        assertEquals(StammdatenRole.DEBITOR, resolution.skipped.single().role)
    }

    @Test
    fun `a postcode carrying a letter is dropped and reported, and the row still goes out`() {
        val resolution =
            tx {
                val supplier =
                    suppliers.createSupplier(name = "Dublin Foods", vatId = "IE1234567X", zip = "D02 X285", city = "Dublin")
                suppliers.withCreditorNo(supplier, "70002")
                resolveAll()
            }

        val account = resolution.accounts.single()
        assertNull(account.postleitzahl, "DATEV rejects the whole file over one letter here")
        assertEquals("Dublin", account.ort, "the rest of the address still goes out")
        val warning = resolution.warnings.single()
        assertEquals(StammdatenIssueCode.NON_NUMERIC_POSTCODE, warning.code)
        assertEquals("70002", warning.konto, "the warning names the account that lost the field")
        assertTrue(resolution.skipped.isEmpty(), "a dropped optional field is not a skipped row")
    }

    @Test
    fun `a VAT id splits into EU-Land and EU-USt-IdNr`() {
        val resolution =
            tx {
                suppliers.withCreditorNo(suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789"), "70001")
                resolveAll()
            }

        val account = resolution.accounts.single()
        assertEquals("DE", account.euLand)
        assertEquals("123456789", account.euUstId)
    }

    /**
     * A merged-away party is not a company any more — the merge re-pointed its roles at the survivor,
     * so exporting it would either duplicate the survivor's accounts or emit an empty shell.
     */
    @Test
    fun `a party merged into another produces no rows`() {
        withApp {
            seedDatevConfig()
            val ids =
                tx {
                    val supplier = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
                    suppliers.withCreditorNo(supplier, "70001")
                    val debtor =
                        debtors.createDebtor(seededShopId, name = "Metro Deutschland", vatId = "DE999999999", debtorNo = "10001")
                    supplier.party.id to debtor.partnerId
                }
            val (survivorId, losingId) = ids
            val merger =
                BusinessPartnerServiceImpl(
                    partners = partners,
                    suppliers = suppliers,
                    debtors = debtors,
                    employees = repository<EmployeeRepository>(),
                    auditService = seed.transactionAuditService(Json),
                    tx = repository<Transactor>(),
                )
            runBlocking { merger.merge(survivorId = survivorId, losingId = losingId, actingEmployeeId = "emp-1") }

            val result = runBlocking { service().exportTransient() }

            assertEquals(2, result.accountCount, "the survivor now carries both roles — two accounts, one company")
            assertEquals(
                2,
                tx { fx.partners.all().count() },
                "the losing row is kept; it just must not be exported",
            )
            val kontos = tx { resolveAll() }.accounts.map { it.konto }
            assertEquals(listOf("10001", "70001"), kontos.sorted())
        }
    }

    /**
     * The same link, read back out of the bytes DATEV will actually receive, so the resolver
     * assertions above cannot drift away from the file.
     */
    @Test
    fun `the generated CSV carries the link in column 232 of both data rows`() {
        withApp {
            seedDatevConfig()
            tx {
                val supplier = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
                suppliers.withCreditorNo(supplier, "70001")
                addDebtorRole(fx.partners[supplier.partnerId], debtorNo = "10001")
            }

            val result = runBlocking { service().exportTransient() }

            // Row 1 is the metadata header, row 2 the column names; data rows follow.
            val dataRows =
                String(result.bytes, Charsets.ISO_8859_1)
                    .split("\r\n")
                    .filter { it.isNotEmpty() }
                    .drop(2)
                    .map { it.split(";") }
            assertEquals(2, dataRows.size)
            dataRows.forEach { assertEquals(DatevStammdatenColumns.TOTAL_COLUMNS, it.size) }

            fun field(
                row: List<String>,
                datevPosition: Int,
            ) = row[datevPosition - 1]

            val byKonto = dataRows.associateBy { field(it, DatevStammdatenColumns.KONTO) }
            assertEquals(setOf("10001", "70001"), byKonto.keys)
            assertEquals(
                "10001",
                field(byKonto.getValue("70001"), DatevStammdatenColumns.VERKNUEPFTES_OPOS_KONTO),
            )
            assertEquals(
                "70001",
                field(byKonto.getValue("10001"), DatevStammdatenColumns.VERKNUEPFTES_OPOS_KONTO),
            )
            assertEquals("EXTF_DebitorenKreditoren.csv", result.fileName)
        }
    }
}
