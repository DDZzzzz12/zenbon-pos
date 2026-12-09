package org.example.project.features.zBon

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.document.DocumentType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.zBon.data.service.ZBonServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.zbon.ZBonServicePorts
import org.example.project.testutils.seed.zbon.notUsed
import org.example.project.testutils.seed.zbon.zBonService
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * `GET /api/z-bon/{id}/pdf` used to hand back a different document than the one it names.
 *
 * `createReport` attributes **every** unswept fiscal Kassenbuch header of the period to the report
 * (`if (header.zBon == null) header.zBon = report`), so `zbon.kasseBuch` is the whole day's cash
 * book — expense receipts, deposits, corrections, both Geldtransit legs — and each of those rows
 * carries its own linked Beleg. Only the aggregate CASH_SALE entry gets the Z-Bon report itself.
 *
 * The old lookup took `kasseBuch.firstOrNull()?.linkedDocument`, i.e. an arbitrary row's document.
 * The failure is quiet: the operator receives a real, well-formed PDF that simply belongs to a
 * different transaction, so nothing looks broken until someone reconciles it.
 */
@DisplayName("ZBonServiceImpl.getZBonPdfBytes document selection")
@Tag("testdb")
class ZBonPdfDocumentSelectionTest {
    private lateinit var db: TestDbScope
    private lateinit var service: ZBonServiceImpl
    private lateinit var employee: UUID
    private var shop = 0L
    private lateinit var tempDir: File

    private val zBonPdfBytes = "%PDF-1.4 THE Z-BON REPORT".toByteArray()
    private val expenseBelegBytes = "%PDF-1.4 SOME EXPENSE RECEIPT".toByteArray()

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        employee = db.seed.admin().id
        shop = db.seed.shop().shopId
        tempDir =
            File.createTempFile("zbon-pdf-test", "").let {
                it.delete()
                it.mkdirs()
                it
            }
    }

    @AfterEach
    fun tearDown() {
        tempDir.deleteRecursively()
        db.close()
    }

    @Test
    fun `returns the Z-Bon report, not another header's Beleg`() {
        val (zbonId, files) = seedDayWithTwoDocuments()
        service = serviceReading(files)

        val bytes = runBlocking { service.getZBonPdfBytes(zbonId) }

        assertEquals(
            zBonPdfBytes.toList(),
            bytes.toList(),
            "the download must return the ZBON_REPORT document, not the expense Beleg that happens " +
                "to sit on the day's earliest Kassenbuch header",
        )
    }

    /**
     * One Z-Bon, two attributed headers: an expense booked earlier in the day (lower id, so it is
     * what `firstOrNull()` used to pick) and the Z-Bon aggregate that carries the report.
     */
    private fun seedDayWithTwoDocuments(): Pair<Long, Map<Long, File>> {
        val now = currentTimeStamp()
        val zbon = db.fiscalRows.zBonOver(shop, employee, now, now, nummer = 1)

        val expenseDoc = newDocument("expense-beleg.pdf", DocumentType.INVOICE.name)
        val zBonDoc = newDocument("zbon-report.pdf", DocumentType.ZBON_REPORT.name)

        newHeader(zbon, KassenbuchEntryType.CASH_EXPENSE, "2026-08-0001", linkedDocumentId = expenseDoc)
        newHeader(zbon, KassenbuchEntryType.CASH_SALE, "2026-08-0002", linkedDocumentId = zBonDoc)

        val files =
            mapOf(
                expenseDoc to File(tempDir, "expense.pdf").apply { writeBytes(expenseBelegBytes) },
                zBonDoc to File(tempDir, "zbon.pdf").apply { writeBytes(zBonPdfBytes) },
            )
        return zbon to files
    }

    private fun newDocument(
        name: String,
        type: String,
    ): Long =
        db.seed.document(
            NewDocument(
                filename = name,
                fileType = type,
                filePath = "2026/08/$name",
                fileSize = 1L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = employee,
                contentHash = "hash-$name",
                mediaType = "application/pdf",
            ),
        )

    private fun newHeader(
        zbon: Long,
        type: KassenbuchEntryType,
        beleg: String,
        linkedDocumentId: Long,
    ): Long =
        db.fiscalRows.kassenbuchHeader(
            shopId = shop,
            cashBookId = db.seed.fiscalBook(shop).id,
            employeeId = employee,
            entryType = type,
            belegNr = beleg,
            belegDatum = "13.08.2026",
            belegtext = "seed",
            waehrung = "EUR",
            totalAmount = BigDecimal.TEN,
            currentBalance = BigDecimal.TEN,
            createdAt = currentTimeStamp(),
            zBonId = zbon,
            linkedDocumentId = linkedDocumentId,
        )

    /** Only `documentManagementService.getDocumentFile` (behind `documents`) is exercised; everything else is inert. */
    private fun serviceReading(files: Map<Long, File>): ZBonServiceImpl =
        db.seed.zBonService(
            ZBonServicePorts(
                terminalRepository = notUsed(),
                documentManagementService =
                    proxy { method, args ->
                        if (method.name == "getDocumentFile") {
                            files.getValue(args!![0] as Long)
                        } else {
                            throw NotImplementedError("unexpected call: ${method.name}")
                        }
                    },
            ),
        )

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T : Any> proxy(noinline handle: (java.lang.reflect.Method, Array<out Any?>?) -> Any?): T =
        Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, args -> handle(method, args) } as T
}
