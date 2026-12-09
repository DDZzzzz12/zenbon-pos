package org.example.project.features.kassenbuch

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.kassenbuch.mapper.toGroupedDetailDto
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.kassenbuchEntryViewLoader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("testdb")
class KassenbuchAggregateMarkerTest {
    private lateinit var db: TestDbScope
    private val loader by lazy { db.seed.kassenbuchEntryViewLoader() }
    private var shopId = 0L
    private lateinit var employeeId: UUID

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shopId = db.seed.shop().shopId
        employeeId = db.seed.admin().id
    }

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `aggregate flag persists and surfaces on the detail dto, manual entries default false`() {
        val aggregate =
            db.seed.kassenbuchEntry(
                shopId = shopId,
                employeeId = employeeId,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_SALE,
                        belegNr = "2026-07-0001",
                        vorzBetrag = "50.0",
                        belegDatum = "09.07.2026",
                        belegtext = "ZBon Nr. 1",
                        isZbonAggregate = true,
                    ),
                lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "50.0", ustSatz = "19")),
            )
        assertTrue(db.seed.header(aggregate).isZbonAggregate)
        assertTrue(view(aggregate).toGroupedDetailDto("EUR", linkedDocument = null).isZbonAggregate)

        val manual =
            db.seed.kassenbuchEntry(
                shopId = shopId,
                employeeId = employeeId,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = KassenbuchEntryType.CASH_EXPENSE,
                        belegNr = "2026-07-0002",
                        vorzBetrag = "-10.0",
                        belegDatum = "09.07.2026",
                        belegtext = "Barausgabe",
                    ),
                lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "-10.0", ustSatz = "19")),
            )
        assertFalse(db.seed.header(manual).isZbonAggregate)
        assertFalse(view(manual).toGroupedDetailDto("EUR", linkedDocument = null).isZbonAggregate)
    }

    /** Header [id]'s view, read through the production loader. */
    private fun view(id: Long) = db.seed.read { loader.load(id) }!!
}
