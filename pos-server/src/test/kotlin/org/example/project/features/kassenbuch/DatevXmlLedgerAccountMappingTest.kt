package org.example.project.features.kassenbuch

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.datev.Kontenrahmen
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.utils.datev.DatevAccountMappingDefaults
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.service.DatevXmlExportServiceImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.exportEntry
import org.example.project.testutils.seed.closing.kassenbuchExportSource
import org.example.project.testutils.seed.kassenbuchEntry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("testdb")
class DatevXmlLedgerAccountMappingTest {
    private lateinit var db: TestDbScope
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord

    private inline fun <reified T : Any> noopProxy(): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            throw NotImplementedError("Stub: ${T::class.simpleName}.${method.name} not expected here")
        } as T
    }

    private val service by lazy {
        DatevXmlExportServiceImpl(
            source = db.seed.kassenbuchExportSource(),
            zBonService = noopProxy(),
            configManager = noopProxy(),
            exportLogService = noopProxy(),
            tx = noopProxy(),
        )
    }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shop = db.seed.shop()
        employee = db.seed.admin()
    }

    @AfterEach
    fun teardown() = db.close()

    private fun saleWithGutschein() =
        db.seed.kassenbuchEntry(
            shopId = shop.shopId,
            employeeId = employee.id,
            headerData =
                KassenbuchDto.KassenbuchData(
                    entryType = KassenbuchEntryType.CASH_SALE,
                    belegNr = "2026-07-0200",
                    vorzBetrag = "80.0",
                    belegDatum = "08.07.2026",
                    belegtext = "Barverkauf",
                ),
            lineItemsData =
                listOf(
                    KassenbuchDto.LineItemData(vorzBetrag = "100.0", ustSatz = "19"),
                    KassenbuchDto.LineItemData(vorzBetrag = "-20.0", ustSatz = "19", kind = KassenbuchLineKind.GUTSCHEIN),
                ),
        )

    @Test
    fun `mapped accounts appear per line, legacy path keeps raw header fields`() {
        val mapping = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR03, emptyList())
        run {
            val header = saleWithGutschein()

            val mapped = service.mapHeaderToEntries(db.seed.exportEntry(header), mapping)
            assertEquals("8400", mapped[0].accountNo) // Erlöse 19 %
            assertEquals("8720", mapped[1].accountNo) // Erlösschmälerungen 19 %
            assertNull(mapped[0].buCode)

            val legacy = service.mapHeaderToEntries(db.seed.exportEntry(header), null)
            assertNull(legacy[0].accountNo) // raw header.gegenkonto (unset) — byte-identical to today
            assertNull(legacy[1].accountNo)
        }
    }
}
