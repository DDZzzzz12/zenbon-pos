package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.kassenbuch.domain.KassenbuchBelegNumbers
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.nextBelegNr
import org.example.project.testutils.seed.services.asLocalDateTime
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The Beleg-Nr series past `…-9999` through the production service graph (fiscal slice 4,
 * ruling 7). The fiscal book already holds `…-9999` and `…-10000` of the current month: base issued `…-10000` again
 * for every further booking (text maximum); now every writer continues `…-10001`, `…-10002`, …, because every path
 * takes its number from the one `KassenbuchEntryWriter.nextBelegNr`.
 */
@DisplayName("The Beleg-Nr series continues numerically past 9999 (H2 bridge)")
@Tag("testdb")
class KassenbuchBelegNumberSeriesTest {
    private lateinit var db: TestDbScope

    @Test
    fun `a month holding 9999 and 10000 continues with 10001 on every writer`() =
        scenario {
            val prefix = KassenbuchBelegNumbers.prefix(currentTimeStamp())
            seedSeries(ladenkasse(), "$prefix-9999", "$prefix-10000")

            assertEquals("$prefix-10001", nextBelegNrOfFiscalBook(), "the writer's next Beleg-Nr of the fiscal book before any booking")

            val entry = kassenbuch().createEntry(admin(), DEVICE, deposit("5.00"))
            assertEquals("$prefix-10001", entry.belegNr, "createEntry through the service")

            val transfer = transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, "10.00"))
            assertEquals("$prefix-10002", transfer.fromBelegNr, "the transfer leg out of the Ladenkasse")

            assertEquals("$prefix-10003", nextBelegNrOfFiscalBook(), "the writer's next Beleg-Nr of the fiscal book after both")
            val series = belegNrsOf(ladenkasse())
            assertEquals(series.distinct(), series, "no number issued twice: $series")
        }

    // ── harness ───────────────────────────────────────────────────────────────────────────────

    private val fixture by lazy { ClosingTippedDay(db.seed, DEVICE, "KBS") }
    private lateinit var docRoot: File
    private var tresorId = 0L
    private var receipts = 0

    private val overrides =
        module {
            single<IShopConfigurationManager> {
                object : IShopConfigurationManager by ShopConfigurationManager {
                    override suspend fun getDocumentStoragePath(): String = docRoot.absolutePath
                }
            }
        }

    private fun scenario(block: suspend () -> Unit) {
        docRoot = Files.createTempDirectory("beleg-series").toFile()
        try {
            testDbApp(setupData = {
                db = it
                seed()
            }, overrides = listOf(overrides)) { _, _ -> block() }
        } finally {
            BillNumberTracker.clearAll()
            docRoot.deleteRecursively()
        }
    }

    private fun seed() {
        fixture.seed(emptyList())
        fixture.fund(null, "100.00")
        tresorId = fixture.createBook("Tresor")
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    /**
     * Raw rows numbered [belegNrs] in [cashBookId], each a copy of the book's last row's shop, employee, Beleg date and
     * booking time carrying the book's balance on (no amount). No writer stores a chosen Beleg-Nr, so the row builder.
     */
    private fun seedSeries(
        cashBookId: Long,
        vararg belegNrs: String,
    ) {
        belegNrs.forEach { belegNr ->
            val last = db.sql.rows("SELECT * FROM kassenbuch_header WHERE cash_book_id = ? ORDER BY id DESC LIMIT 1", cashBookId).single()
            db.fiscalRows.kassenbuchHeader(
                shopId = (last["shop_id"] as Number).toLong(),
                cashBookId = cashBookId,
                employeeId = last["employee_id"] as UUID,
                entryType = KassenbuchEntryType.CASH_DEPOSIT,
                belegNr = belegNr,
                belegDatum = last["beleg_datum"] as String,
                belegtext = "Vorlauf",
                waehrung = "EUR",
                totalAmount = java.math.BigDecimal.ZERO,
                currentBalance = last["current_balance"] as java.math.BigDecimal,
                tseSigningStatus = org.example.project.core.domain.enums.tse.TseSigningStatus.NOT_APPLICABLE,
                isLocked = false,
                isZbonAggregate = false,
                createdAt = last["created_at"].asLocalDateTime()!!,
            )
        }
    }

    private fun nextBelegNrOfFiscalBook(): String = db.seed.nextBelegNr(db.seed.firstShop().shopId, null)

    private fun deposit(amount: String) =
        KassenbuchDto.CreateKassenbuchEntryRequestDto(
            entryType = KassenbuchEntryType.CASH_DEPOSIT,
            lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = amount)),
            belegtext = "Wechselgeld",
            documentId = receipt(),
        )

    private fun transfer(
        from: Long,
        to: Long,
        amount: String,
    ) = CashBookDto.CreateTransferRequestDto(from, to, amount, today(), note = "Abschöpfung")

    /** A receipt as an upload leaves it: a file under the document root plus its row. */
    private fun receipt(): Long {
        receipts += 1
        val name = "receipt-$receipts.pdf"
        val bytes = "%PDF-1.4 $name".toByteArray()
        File(docRoot, "receipts/$name").apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
        return db.seed.documentRow(
            NewDocument(
                filename = name,
                fileType = "RECEIPT",
                filePath = "receipts/$name",
                fileSize = bytes.size.toLong(),
                uploadedAt = currentTimeStamp(),
                uploadedBy = UUID.fromString(admin()),
                contentHash = "beleg-series-$name-${UUID.randomUUID()}",
            ),
        )
    }

    @Suppress("DEPRECATION")
    private fun today(): String = currentTimeStamp().date.let { "%02d.%02d.%04d".format(it.dayOfMonth, it.monthNumber, it.year) }

    private fun kassenbuch(): KassenbuchService = koin()

    private fun transfers(): CashBookTransferService = koin()

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    private fun admin(): String = db.sql.string("SELECT employee_id FROM employees WHERE username = 'admin'")!!

    private fun ladenkasse(): Long = db.sql.long("SELECT id FROM cash_book WHERE is_fiscal = TRUE")

    private fun belegNrsOf(cashBookId: Long): List<String> =
        db.sql.strings("SELECT beleg_nr FROM kassenbuch_header WHERE cash_book_id = ? ORDER BY id", cashBookId).map { it!! }

    private companion object {
        const val DEVICE = "beleg-series-device"
    }
}
