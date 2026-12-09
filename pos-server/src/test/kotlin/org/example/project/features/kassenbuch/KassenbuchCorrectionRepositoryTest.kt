package org.example.project.features.kassenbuch

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.kassenbuchEntry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@DisplayName("Kassenbuch – correction link queries")
@Tag("testdb")
class KassenbuchCorrectionRepositoryTest {
    private lateinit var db: TestDbScope
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shop = db.seed.shop()
        employee = db.seed.admin()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    // -------------------------------------------------------------------------
    // Helper: seed a simple Kassenbuch header via the repository (within a
    // transaction — matches the pattern from KassenbuchServiceReplaceDocumentTest)
    // -------------------------------------------------------------------------

    private var belegCounter = 0

    @Suppress("DefaultLocale")
    private fun seedEntry(
        entryType: KassenbuchEntryType = KassenbuchEntryType.CASH_SALE,
        gross: String = "100.0",
        correctsHeaderId: Long? = null,
        correctionRole: CorrectionRole? = null,
    ): Long =
        run {
            val belegNr = "2026-06-${String.format("%04d", ++belegCounter)}"
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = entryType,
                        belegNr = belegNr,
                        vorzBetrag = gross,
                        belegDatum = "24.06.2026",
                        belegtext = "Test entry",
                        correctsHeaderId = correctsHeaderId,
                        correctionRole = correctionRole,
                    ),
                lineItemsData =
                    listOf(
                        KassenbuchDto.LineItemData(vorzBetrag = gross),
                    ),
            )
        }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun `hasReversal is false until a REVERSAL entry references the header`() {
        val original = seedEntry(KassenbuchEntryType.CASH_SALE, gross = "100.0")

        run {
            assertFalse(KassenbuchRecordRepositoryImpl(db.engine).hasReversal(original))
        }

        seedEntry(
            entryType = KassenbuchEntryType.CORRECTION_OUT,
            gross = "100.0",
            correctsHeaderId = original,
            correctionRole = CorrectionRole.REVERSAL,
        )

        run {
            assertTrue(KassenbuchRecordRepositoryImpl(db.engine).hasReversal(original))
        }
    }

    @Test
    fun `hasReversal remains false when only a RE_ENTRY references the header`() {
        val original = seedEntry(KassenbuchEntryType.CASH_SALE, gross = "50.0")
        seedEntry(
            entryType = KassenbuchEntryType.CASH_SALE,
            gross = "50.0",
            correctsHeaderId = original,
            correctionRole = CorrectionRole.RE_ENTRY,
        )

        run {
            assertFalse(KassenbuchRecordRepositoryImpl(db.engine).hasReversal(original))
        }
    }

    @Test
    fun `correctionsOf returns both reversal and re-entry`() {
        val original = seedEntry(KassenbuchEntryType.CASH_SALE, gross = "100.0")
        seedEntry(KassenbuchEntryType.CORRECTION_OUT, "100.0", original, CorrectionRole.REVERSAL)
        seedEntry(KassenbuchEntryType.CASH_SALE, "90.0", original, CorrectionRole.RE_ENTRY)

        run {
            val corrections = KassenbuchRecordRepositoryImpl(db.engine).correctionsOf(original)
            assertEquals(2, corrections.size)
            assertEquals(
                setOf(CorrectionRole.REVERSAL, CorrectionRole.RE_ENTRY),
                corrections.mapNotNull { it.correctionRole }.toSet(),
            )
        }
    }

    @Test
    fun `correctionsOf returns empty list when no corrections exist`() {
        val original = seedEntry(KassenbuchEntryType.CASH_SALE, gross = "75.0")

        run {
            val corrections = KassenbuchRecordRepositoryImpl(db.engine).correctionsOf(original)
            assertEquals(0, corrections.size)
        }
    }
}
