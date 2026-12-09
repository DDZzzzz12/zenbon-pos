package org.example.project.features.dsfinvk

import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto.BusinessCaseNames
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto.BusinessCaseTypes
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.export.dsfinvk.builder.KassenbuchDsfinvkMapping
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkEntry
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.zBonRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * F54 #2 and #3 — one name per thing in the DSFinV-K export.
 *
 * #2: `TrinkgeldAN` was "Trinkgeld (AN)" on bill rows and "Trinkgeld Arbeitnehmer" on Kassenbuch
 * rows. Both now read [BusinessCaseNames.TRINKGELD_AN], the bill-side label that shipped first.
 *
 * #3: a Kassenbuch cash tender hardcoded ZAHLART_NAME "Bar" while a cash bill carries its stored
 * payment-type name (an operator's "BAR"), so payment.csv listed cash twice in a mixed closing and
 * under a different casing in a Kassenbuch-only one. The Kassenbuch row now carries the stored name.
 */
@Tag("testdb")
@DisplayName("DSFinV-K: one GV_NAME for TrinkgeldAN, one ZAHLART_NAME for cash (F54)")
class DsfinvkTipAndCashNamingTest {
    private lateinit var db: FiscalTestDb

    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private var zBon = 0L
    private val service by lazy { db.seed.dsfinvkExportService(json = Json { ignoreUnknownKeys = true }) }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
        shop = db.seed.shop()
        employee = db.seed.admin()
        zBon = db.fiscal.zBonFullDay(shop.shopId, employee.id)
    }

    @AfterEach
    fun teardown() = db.close()

    private fun withdrawal(belegNr: String): Long =
        db.seed
            .kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_WITHDRAWAL,
                        belegNr = belegNr,
                        vorzBetrag = "-12.50",
                        belegDatum = "04.10.2026",
                        belegtext = "TA:Trinkgeld-Auszahlung Anna",
                    ),
                lineItemsData =
                    listOf(KassenbuchDto.LineItemData(vorzBetrag = "-12.50", ustSatz = null, kind = KassenbuchLineKind.EMPLOYEE_TIP)),
            ).also { db.fiscal.update("kassenbuch_header", "id", it, arrayOf("zbon_id" to zBon)) }

    private fun kassenbuchCashRow(): DsfinvkExportDto.BonkopfZahlartenRowDto =
        run {
            service
                .generateAvPayments(
                    emptyList(),
                    emptyList(),
                    listOf(db.seed.dsfinvkEntry(withdrawal("2026-10-0101"))),
                    listOf(db.seed.zBonRecord(zBon)),
                    "K1",
                    db.seed.repository<PaymentTypeRepository>().getAllPaymentTypes(includeInactive = true),
                ).single()
        }

    @Test
    fun `the Kassenbuch side names TrinkgeldAN exactly as the bill side does`() {
        assertEquals(BusinessCaseNames.TRINKGELD_AN, KassenbuchDsfinvkMapping.getGvName(BusinessCaseTypes.TRINKGELD_AN))
        assertEquals("Trinkgeld (AN)", BusinessCaseNames.TRINKGELD_AN, "the label bill-side exports have carried since tips shipped")
    }

    @Test
    fun `a Kassenbuch cash tender carries the stored cash payment-type name`() {
        db.seed.paymentType(name = "BAR", isCash = true)

        val row = kassenbuchCashRow()

        assertEquals(DsfinvkExportDto.PaymentTypes.BAR, row.zahlartTyp, "ZAHLART_TYP stays the DSFinV-K code")
        assertEquals("BAR", row.zahlartName)
    }

    @Test
    fun `an inactive or voucher cash type does not win over the active cash type`() {
        db.seed.write { db.seed.repository<PaymentTypeRepository>().createPaymentType("Altes Bargeld", isCash = true, isActive = false) }
        db.seed.paymentType(name = "Bargeld", isCash = true)

        assertEquals("Bargeld", kassenbuchCashRow().zahlartName)
    }

    @Test
    fun `without any cash payment type the canonical Bar is used`() {
        db.seed.paymentType(name = "EC-KARTE", isCash = false)

        assertEquals(DsfinvkExportDto.PaymentTypes.BAR, kassenbuchCashRow().zahlartName)
    }

    /** The visible symptom: a closing with a cash bill and a cash Kassenbuch entry lists cash ONCE. */
    @Test
    fun `payment csv lists cash once when a bill and a Kassenbuch entry share a closing`() {
        db.seed.paymentType(name = "BAR", isCash = true)
        val kassenbuchRow = kassenbuchCashRow()
        val billRow =
            kassenbuchRow.copy(bonId = "bill-1", zahlartName = "BAR", basiswaehBetrag = "30.00")

        val summary =
            service.generatePaymentSummaries(listOf(db.seed.zBonRecord(zBon)), "K1", listOf(billRow, kassenbuchRow), emptySet())

        val cash = summary.filter { it.zahlartTyp == DsfinvkExportDto.PaymentTypes.BAR }
        assertEquals(1, cash.size, "one Bar row, not BAR + Bar: $summary")
        assertEquals("BAR", cash.single().zahlartName)
    }
}
