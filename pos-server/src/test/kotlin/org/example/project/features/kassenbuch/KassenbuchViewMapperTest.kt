package org.example.project.features.kassenbuch

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.ZBonCloseReaderImpl
import org.example.project.features.kassenbuch.domain.KassenbuchDatevText
import org.example.project.features.kassenbuch.domain.service.KassenbuchEntryViewLoader
import org.example.project.features.kassenbuch.mapper.toGroupedDetailDto
import org.example.project.features.kassenbuch.mapper.toKassenbuchEntryResponseDto
import org.example.project.features.payment.data.repository.PaymentTypeRepositoryImpl
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.testutils.CountingSqlDriver
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.nextBelegNr
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.toDecimalString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The view-side behaviour of the Kassenbuch mappers that the read goldens do not pin.
 *
 * Until the entity DTO mappers were deleted, this test compared the view mappers with them for every header of the
 * fiscal golden scenario and of a local seed. The scenario half is now pinned by the `kassenbuch-reads` goldens of
 * `FiscalKassenbuchReadGoldenTest` (`entry-*`, `detail-*`, `history-*`, `recent-5`, `search-*`, `window.json`),
 * which were recorded on the start code through the entity mappers and must stay byte-identical. What is left here
 * is what those goldens cannot see:
 * - a broken transfer pairing (a three-leg transfer id and an orphan single leg): loading logs nothing, and the
 *   detail mapper warns exactly once per leg, with the text and logger the entity mapper used;
 * - the local seed's edge rows the scenario lacks (Kostmenge and Skonto at the column scale, a deactivated payment
 *   type, an empty Beleg text, an entry with no lines), each pinned to the value the parity run proved;
 * - the loader's statement count, which does not grow with the number of headers.
 */
@Tag("testdb")
class KassenbuchViewMapperTest {
    private lateinit var db: TestDbScope

    @Test
    fun `a broken transfer warns once per leg in the detail mapper and never on load`() =
        withTestDb {
            val seeded = run { LocalSeed().seed() }
            val loader = loader(db.engine)
            val records = KassenbuchRecordRepositoryImpl(db.engine)
            db.seed.read {
                val loadWarnings =
                    warningsDuring {
                        loader.load(seeded.all.map { assertNotNull(records.findHeader(it)) })
                        seeded.all.forEach { loader.load(it) }
                    }
                assertTrue(loadWarnings.isEmpty(), "loading logs nothing, broken transfers included:\n$loadWarnings")

                seeded.threeLegs.forEach { id ->
                    val others = seeded.threeLegs.filter { it != id }
                    assertEquals(
                        listOf("KassenbuchMapper: Transfer transfer-3 on header $id has 2 counter-leg(s) ($others); reporting no counter-booking"),
                        detailWarnings(loader, id),
                        "the warn of leg $id",
                    )
                }
                assertEquals(
                    listOf("KassenbuchMapper: Transfer transfer-orphan on header ${seeded.orphan} has 0 counter-leg(s) ([]); reporting no counter-booking"),
                    detailWarnings(loader, seeded.orphan),
                    "the warn of the orphan leg",
                )
                seeded.threeLegs.forEach { id -> assertEquals(2, assertNotNull(loader.load(id)).transferSiblingIds.size, "siblings of $id") }
                assertTrue(assertNotNull(loader.load(seeded.orphan)).transferSiblingIds.isEmpty(), "an orphan leg has no sibling")
            }
        }

    @Test
    fun `Kostmenge and Skonto, a deactivated payment type, an empty text and no lines map as the entities did`() =
        withTestDb {
            val seeded = run { LocalSeed().seed() }
            val loader = loader(db.engine)
            db.seed.read {
                val kost = assertNotNull(loader.load(seeded.withKostmengeAndSkonto))
                val kostLine = kost.lines.single()
                assertEquals("1.0000", kostLine.kostmenge?.toString(), "kostmenge at scale 4")
                assertEquals("2.50", kostLine.skonto?.toString(), "skonto at scale 2")
                val kostEntry = kost.toKassenbuchEntryResponseDto()
                assertEquals("1.0000", kostEntry.kostmenge, "the entry's kostmenge")
                assertEquals("2.50", kostEntry.skonto, "the entry's skonto")
                val belegNr = kost.header.belegNr
                assertTrue(
                    kostEntry.datevExportLine.endsWith(";$belegNr;0108;Büromaterial - Papier;19;9;4930;K1;K2;1.0000;2.50;Quittung"),
                    "the entry's DATEV line carries the DDMM date: ${kostEntry.datevExportLine}",
                )
                assertTrue(
                    kost.toGroupedDetailDto("EUR", null, true).alreadyReversed,
                    "alreadyReversed is the caller's flag, also on a row with no reversal",
                )
                val kostDetailLine = kost.toGroupedDetailDto("EUR", null).lineItems.single()
                assertEquals("1.0000", kostDetailLine.kostmenge, "the detail line's kostmenge")
                assertEquals("2.50", kostDetailLine.skonto, "the detail line's skonto")
                assertTrue(
                    kostDetailLine.datevExportLine.endsWith(";$belegNr;01.08.2026;Büromaterial - Papier;19;9;4930;K1;K2;1.0000;2.50;Quittung"),
                    "a line's DATEV line carries the stored Beleg date: ${kostDetailLine.datevExportLine}",
                )

                val signed = assertNotNull(loader.load(seeded.signed))
                assertEquals("sig-1", signed.tse?.signature)
                assertEquals(1L, signed.zBonNummer)
                assertEquals(
                    listOf(null, "Karte", "Alt-Karte"),
                    signed.toGroupedDetailDto("EUR", null).lineItems.map { it.paymentTypeName },
                    "a deactivated type is named too",
                )
                assertEquals("sig-1", signed.toKassenbuchEntryResponseDto().tseSignature, "the TSE signature on the entry")

                val emptyText = assertNotNull(loader.load(seeded.emptyText))
                assertEquals(false, KassenbuchDatevText.canBeExported(emptyText), "empty Beleg text")
                assertEquals(false, emptyText.toKassenbuchEntryResponseDto().canBeExported, "empty Beleg text on the entry")
                assertEquals("RechNr: ${emptyText.header.belegNr}", KassenbuchDatevText.formattedBookingText(emptyText.header))

                val noLines = assertNotNull(loader.load(seeded.noLines))
                assertTrue(noLines.lines.isEmpty(), "an entry with no lines")
                val noLinesEntry = noLines.toKassenbuchEntryResponseDto()
                assertEquals("", noLinesEntry.datevExportLine, "no export line without lines")
                assertEquals(noLines.header.totalAmount.toDecimalString(), noLinesEntry.vorzBetrag, "the total stands in for the first line")
                assertEquals(false, noLinesEntry.canBeExported, "no lines, not exportable")
            }
        }

    @Test
    fun `the loader runs a fixed number of statements for 1 and for 50 headers`() =
        withTestDb {
            val (plainId, ids) = run { LocalSeed().seedUniform(count = 51) }
            val counting = CountingSqlDriver(db.engine.driver)
            val engine =
                object : DatabaseEngine by db.engine {
                    override val driver: app.cash.sqldelight.db.SqlDriver = counting
                }
            val loader = loader(engine)
            val records = KassenbuchRecordRepositoryImpl(db.engine)

            fun statementsFor(headerIds: List<Long>): List<String> =
                db.seed.read {
                    val headers = headerIds.map { assertNotNull(records.findHeader(it)) }
                    counting.clear()
                    val views = loader.load(headers)
                    assertEquals(headerIds, views.map { it.header.id }, "input order kept")
                    counting.captured.toList()
                }

            val single = statementsFor(ids.take(1))
            val fifty = statementsFor(ids.drop(1).reversed())
            // lines, books, corrected headers, transfer legs, Z-Bon numbers, TSE rows, employee numbers, payment types.
            assertEquals(8, single.size, "statements for 1 header:\n${single.joinToString("\n")}")
            assertEquals(single.size, fifty.size, "statements for 1 header:\n$single\nfor 50:\n$fifty")

            // A header with nothing to batch but its lines, book and employee: no payment-type read, nor any other.
            val plain = statementsFor(listOf(plainId))
            assertTrue(single.any { "FROM payment_type" in it }, "the payment-type read is recognised:\n$single")
            assertTrue(plain.none { "FROM payment_type" in it }, "no payment-type read without a payment-type line:\n$plain")
            assertEquals(3, plain.size, "lines, books and employee numbers only:\n${plain.joinToString("\n")}")
        }

    /** The WARN-or-worse messages the detail DTO of header [id] emits. */
    private fun detailWarnings(
        loader: KassenbuchEntryViewLoader,
        id: Long,
    ): List<String> {
        val view = assertNotNull(loader.load(id))
        return warningsDuring { assertNull(view.toGroupedDetailDto("EUR", null).counterpartyHeaderId, "no counter-leg for $id") }
    }

    private fun loader(engine: DatabaseEngine): KassenbuchEntryViewLoader =
        KassenbuchEntryViewLoader(
            KassenbuchRecordRepositoryImpl(engine),
            CashBookRecordRepositoryImpl(engine, ::currentTimeStamp),
            ZBonCloseReaderImpl(engine),
            TseTransactionRepositoryImpl(engine),
            EmployeeRepositoryImpl(engine),
            PaymentTypeRepositoryImpl(engine, ::currentTimeStamp),
        )

    private fun withTestDb(body: () -> Unit) {
        db = TestDbScope.open()
        try {
            body()
        } finally {
            db.close()
        }
    }

    /** The WARN-or-worse messages, with their logger, that any logger emits while [body] runs. */
    private fun warningsDuring(body: () -> Unit): List<String> {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            body()
        } finally {
            root.detachAppender(appender)
            appender.stop()
        }
        return appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { "${it.loggerName}: ${it.formattedMessage}" }
    }

    /** What [LocalSeed.seed] wrote, by role. */
    private class Seeded(
        val all: List<Long>,
        val threeLegs: List<Long>,
        val orphan: Long,
        val withKostmengeAndSkonto: Long,
        val signed: Long,
        val emptyText: Long,
        val noLines: Long,
    )

    /**
     * Kassenbuch rows written through the production `KassenbuchEntryWriter`, as production writes them; the signing
     * stamp (a TSE row, SIGNED, the Z-Bon) and one header Gegenkonto, which no writer sets after the insert, by the row
     * builder.
     */
    private inner class LocalSeed {
        private val shop = db.seed.shop()
        private val employee = db.seed.admin()
        private val kasse = db.seed.fiscalBook(shop.shopId).id
        private val tresor = db.seed.cashBook(shop.shopId, "Tresor", false, "1010").id
        private val card = db.seed.paymentType(name = "Karte", isCash = false)
        private val retiredCard =
            db.seed.write {
                db.seed.repository<PaymentTypeRepository>().createPaymentType("Alt-Karte", isCash = false, isActive = false)
            }
        private val zBon: Long = db.fiscalRows.zBonOver(shop.shopId, employee.id, AT, AT, nummer = 1L)
        private var tanr = 0L

        fun seed(): Seeded {
            val plain = entry(KassenbuchEntryType.CASH_DEPOSIT, "100.00", "Einlage")
            val first = leg(kasse, tresor, "transfer-3", "-30.00")
            val second = leg(tresor, kasse, "transfer-3", "30.00")
            val third = leg(tresor, kasse, "transfer-3", "30.00")
            val orphan = leg(kasse, tresor, "transfer-orphan", "-20.00")
            val withKost =
                entry(
                    KassenbuchEntryType.CASH_EXPENSE,
                    "-11.90",
                    "Büromaterial",
                    line = KassenbuchDto.LineItemData(vorzBetrag = "-11.90", ustSatz = "19", belegtext = "Papier", kostmenge = 1.0, skonto = 2.5),
                    bu = "9",
                    kost1 = "K1",
                    kost2 = "K2",
                    nachricht = "Quittung",
                )
            db.fiscalRows.update("kassenbuch_header", "id", withKost, arrayOf("gegenkonto" to "4930"))
            val signed = signedAggregate()
            val plainBelegNr = db.seed.header(plain).belegNr
            val reversal =
                entry(
                    KassenbuchEntryType.CORRECTION_OUT,
                    "-100.00",
                    "Storno zu $plainBelegNr",
                    correctsHeaderId = plain,
                    correctionRole = CorrectionRole.REVERSAL,
                )
            val reEntry =
                entry(
                    KassenbuchEntryType.CASH_DEPOSIT,
                    "90.00",
                    "Einlage",
                    correctsHeaderId = plain,
                    correctionRole = CorrectionRole.RE_ENTRY,
                )
            val emptyText = entry(KassenbuchEntryType.CASH_DEPOSIT, "5.00", "")
            val noLines = entry(KassenbuchEntryType.CASH_DEPOSIT, "0.00", "Ohne Zeilen", lines = emptyList())
            val all = listOf(plain, first, second, third, orphan, withKost, signed, reversal, reEntry, emptyText, noLines)
            return Seeded(
                all = all,
                threeLegs = listOf(first, second, third),
                orphan = orphan,
                withKostmengeAndSkonto = withKost,
                signed = signed,
                emptyText = emptyText,
                noLines = noLines,
            )
        }

        /**
         * [count] headers of one shape, so every batch of the loader is non-empty for 1 header as for 50: each corrects
         * one base entry, is a leg of a transfer pair into the Tresor, belongs to the Z-Bon, is signed, and carries a
         * NON_CASH_PAYMENT line with a payment type. Also returns the base entry's id: a plain entry with none of these.
         */
        fun seedUniform(count: Int): Pair<Long, List<Long>> {
            val base = entry(KassenbuchEntryType.CASH_DEPOSIT, "100.00", "Einlage")
            val uniform = (1..count).map { n -> uniformHeader(base, n) }
            return base to uniform
        }

        private fun uniformHeader(
            baseId: Long,
            n: Int,
        ): Long {
            val header =
                entry(
                    KassenbuchEntryType.CASH_SALE,
                    "5.00",
                    "Umsatz $n",
                    line = KassenbuchDto.LineItemData(vorzBetrag = "5.00", kind = KassenbuchLineKind.NON_CASH_PAYMENT, paymentTypeId = card.id),
                    correctsHeaderId = baseId,
                    correctionRole = CorrectionRole.RE_ENTRY,
                    counterpartyBookId = tresor,
                    transferId = "pair-${(n + 1) / 2}",
                )
            sign(header)
            return header
        }

        /** A signed Z-Bon aggregate with a cash line and a NON_CASH_PAYMENT line carrying the card payment type. */
        private fun signedAggregate(): Long {
            val header =
                db.seed.kassenbuchEntry(
                    shopId = shop.shopId,
                    employeeId = employee.id,
                    headerData =
                        KassenbuchDto.KassenbuchData(
                            entryType = KassenbuchEntryType.CASH_SALE,
                            belegNr = db.seed.nextBelegNr(shop.shopId, kasse),
                            vorzBetrag = "40.00",
                            belegDatum = "01.08.2026",
                            belegtext = "ZBon Nr. 1",
                            cashBookId = kasse,
                            isZbonAggregate = true,
                        ),
                    lineItemsData =
                        listOf(
                            KassenbuchDto.LineItemData(vorzBetrag = "50.00", ustSatz = "19", belegtext = "TE19%"),
                            KassenbuchDto.LineItemData(
                                vorzBetrag = "-10.00",
                                belegtext = "TE:Unbare Zahlung: Karte",
                                kind = KassenbuchLineKind.NON_CASH_PAYMENT,
                                paymentTypeId = card.id,
                            ),
                            KassenbuchDto.LineItemData(
                                vorzBetrag = "-5.00",
                                belegtext = "TE:Unbare Zahlung: Alt-Karte",
                                kind = KassenbuchLineKind.NON_CASH_PAYMENT,
                                paymentTypeId = retiredCard.id,
                            ),
                        ),
                )
            sign(header)
            return header
        }

        /** Stamps [header] signed into the Z-Bon with a TSE row of its own, as the H2 entity writes did. */
        private fun sign(header: Long) {
            tanr += 1
            val tse =
                db.fiscalRows.tseTransaction(
                    tseSerialNumber = "serial",
                    tseSerialHex = "serial",
                    transactionNumber = tanr,
                    tseMode = TseMode.NORMAL,
                    signature = "sig-$tanr",
                    startTime = AT,
                    endTime = LocalDateTime(2026, 8, 1, 10, 0, 1),
                )
            db.fiscalRows.update(
                "kassenbuch_header",
                "id",
                header,
                arrayOf("tse_transaction_id" to tse, "tse_signing_status" to TseSigningStatus.SIGNED, "zbon_id" to zBon),
            )
        }

        private fun leg(
            bookId: Long,
            counterpartyBookId: Long,
            transferId: String,
            amount: String,
        ): Long =
            entry(
                if (amount.startsWith("-")) KassenbuchEntryType.CASH_TRANSFER_OUT else KassenbuchEntryType.CASH_TRANSFER_IN,
                amount,
                "Übertrag",
                bookId = bookId,
                counterpartyBookId = counterpartyBookId,
                transferId = transferId,
            )

        @Suppress("LongParameterList")
        private fun entry(
            type: KassenbuchEntryType,
            amount: String,
            text: String,
            line: KassenbuchDto.LineItemData = KassenbuchDto.LineItemData(vorzBetrag = amount, ustSatz = "0"),
            lines: List<KassenbuchDto.LineItemData> = listOf(line),
            bookId: Long = kasse,
            counterpartyBookId: Long? = null,
            transferId: String? = null,
            correctsHeaderId: Long? = null,
            correctionRole: CorrectionRole? = null,
            bu: String? = null,
            kost1: String? = null,
            kost2: String? = null,
            nachricht: String? = null,
        ): Long =
            db.seed.kassenbuchEntry(
                shopId = shop.shopId,
                employeeId = employee.id,
                headerData =
                    KassenbuchDto.KassenbuchData(
                        entryType = type,
                        belegNr = db.seed.nextBelegNr(shop.shopId, bookId),
                        vorzBetrag = amount,
                        belegDatum = "01.08.2026",
                        belegtext = text,
                        bu = bu,
                        kost1 = kost1,
                        kost2 = kost2,
                        nachricht = nachricht,
                        correctsHeaderId = correctsHeaderId,
                        correctionRole = correctionRole,
                        cashBookId = bookId,
                        counterpartyBookId = counterpartyBookId,
                        transferId = transferId,
                    ),
                lineItemsData = lines,
            )
    }

    private companion object {
        val AT = LocalDateTime(2026, 8, 1, 10, 0)
    }
}
