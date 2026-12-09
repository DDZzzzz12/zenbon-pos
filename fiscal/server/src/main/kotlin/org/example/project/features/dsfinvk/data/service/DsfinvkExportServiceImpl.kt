/**
 * Implementation of DsfinvkExportService for German fiscal compliance CSV export.
 *
 * Handles business logic for DSFinV-K export generation including data extraction,
 * validation, transformation, and ZIP packaging. Coordinates between multiple
 * repositories and generates all required CSV files according to DSFinV-K specification.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.dsfinvk.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.export.dsfinvk.model.TseTarFile
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForBill
import org.example.project.features.dsfinvk.data.service.DsfinvkExportErrors.fileGenerationFailed
import org.example.project.features.dsfinvk.data.service.DsfinvkKassenbuchRows.generateKassenbuchTransactions
import org.example.project.features.dsfinvk.data.service.DsfinvkKassenbuchRows.generateKassenbuchTransactionsTse
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.generateCancellationLineItems
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.generateItemAmounts
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.generateOrderLineItems
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.generateSubItems
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.generateCashPerCurrency
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.cancellationTseOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.originalOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.tseOf
import org.example.project.features.dsfinvk.data.service.DsfinvkReferenceRows.generateAllocationGroups
import org.example.project.features.dsfinvk.data.service.DsfinvkReferenceRows.generateReferences
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.buildTseIdBySerial
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.closingsMissingTaxId
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.generateStammAbschluss
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.generateStammKassen
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.generateStammOrte
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.generateStammTerminals
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.generateStammTse
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.generateStammUst
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.tseSerialKey
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.usedTseIdsByZNr
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionRows.generateCancellationTransactions
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionRows.generateOrderTransactions
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionRows.generateTransactions
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionRows.sortTransactionsForClosing
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionRows.terminalEvidence
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionTseRows.generateCancellationTransactionsTse
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionTseRows.generateOrderTransactionsTse
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionTseRows.generateTransactionsTse
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionTseRows.supersededTransactionsForExport
import org.example.project.features.dsfinvk.data.service.DsfinvkVatRows.generateBonkopfUst
import org.example.project.features.dsfinvk.data.service.DsfinvkVatRows.generateLineVats
import org.example.project.features.dsfinvk.domain.service.DsfinvkExportService
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.zBon.domain.KassenStammdatenSnapshot
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.BillVatRowExpectation
import org.example.project.utils.TestOnlyApi
import org.example.project.utils.formatter.toDecimalString
import org.slf4j.LoggerFactory
import java.io.File
import java.math.BigDecimal
import java.time.format.DateTimeFormatter

/**
 * The DSFinV-K export, `/validate` and `/statistics`.
 *
 * Each request reads in ONE read-only [Transactor] transaction at REPEATABLE READ (one snapshot, no lock, no
 * write). The export's device TAR, the registered archive files and the ZIP are produced after that transaction has
 * ended, so no device or file IO ever runs inside it; a cancelled request ends with its cancellation, checked again
 * after the device call because a provider may swallow the cancellation or not see it while the device works.
 *
 * Production builds it with the public constructor; the `@TestOnlyApi` [withPackager] also takes the [packager], so a
 * test can observe the ZIP build itself.
 *
 * @param json JSON serializer for encoding/decoding (injected from DI)
 */
class DsfinvkExportServiceImpl private constructor(
    private val json: Json,
    /**
     * Every repository the export reads: the Kassenmeldung configuration, the late-signing notes, the TSE archive
     * register (export-and-delete archives that cover periods erased from the device, rt14) and the accounting port
     * naming a till clearing's original bill among them.
     */
    private val sources: DsfinvkSources,
    /** The read transactions of the export, `/validate` and `/statistics`. */
    private val tx: Transactor,
    /** Mode-aware TSE admin access for the TAR export (H10). Null only in tests that don't exercise TAR. */
    private val tseAdminProvider: org.example.project.features.tse.domain.provider.TseAdminProvider? = null,
    /** Chooses the TARs the package ships; reads the registered archive files, outside any transaction. */
    private val tseTarAssembly: TseTarAssembly,
    /** Builds the ZIP from the rows and the TARs (device TAR first); [DsfinvkPackageRows.zip] in production. */
    private val packager: (DsfinvkPackageRows, List<TseTarFile>) -> ByteArray,
) : DsfinvkExportService {
    /** The export as Koin wires it: the ZIP is built by [DsfinvkPackageRows.zip]. */
    constructor(
        json: Json,
        sources: DsfinvkSources,
        tx: Transactor,
        tseAdminProvider: org.example.project.features.tse.domain.provider.TseAdminProvider? = null,
        tseTarAssembly: TseTarAssembly = TseTarAssembly(),
    ) : this(json, sources, tx, tseAdminProvider, tseTarAssembly, DsfinvkPackageRows::zip)

    private val reader = DsfinvkPeriodReader(sources)

    /** The Stamm_Terminals sources, for a closing's snapshot terminals and the live terminal fallback. */
    private val kassenSources =
        KassenStammdatenSnapshot.Sources(
            config = sources.config,
            shops = sources.shops,
            zBons = sources.zBons,
            terminals = sources.terminals,
        )

    private val logger = LoggerFactory.getLogger(DsfinvkExportServiceImpl::class.java)

    companion object {
        /** The export with [packager] in place of the ZIP build ([DsfinvkPackageRows.zip]), for a test that observes it. */
        @TestOnlyApi
        fun withPackager(
            json: Json,
            sources: DsfinvkSources,
            tx: Transactor,
            tseAdminProvider: org.example.project.features.tse.domain.provider.TseAdminProvider?,
            tseTarAssembly: TseTarAssembly,
            packager: (DsfinvkPackageRows, List<TseTarFile>) -> ByteArray,
        ): DsfinvkExportServiceImpl = DsfinvkExportServiceImpl(json, sources, tx, tseAdminProvider, tseTarAssembly, packager)

        /**
         * KABS-6 tax-id requirement — shared by the export gate and the /validate error entry.
         *
         * Round-7 C4: the requirement is a property of the EXPORTED CLOSING, not of the shop's
         * current configuration, so the message names the offending Z_NR. Editing the shop
         * settings cannot repair a closing that already carries a snapshot (round-5 KABS-2) — an
         * operator who is not told that will "fix" the settings and re-run into the same 422.
         */
        private fun missingTaxIdMessage(zNrs: List<Long>): String =
            "DSFinV-K export requires Steuernummer or USt-IdNr (§ 14 Abs. 4 Nr. 2 UStG) — " +
                "neither is present for Z_NR ${zNrs.joinToString(", ")}. A Kassenabschluss carries " +
                "the Stammdaten snapshot taken when it was closed; configuring the shop settings " +
                "now fixes only closings taken afterwards"
    }

    // The BuildConfig software brand/version fallbacks that used to live here now belong to
    // KassenStammdatenSnapshot.resolveLive (round-7 C3): they are Stamm_Kassen values, and
    // resolving them at the emit site meant a closing's KASSE_SW_BRAND/KASSE_SW_VERSION tracked
    // the RUNNING binary instead of the one it was closed under.

    /** Date formatter for DSFinV-K date format (YYYY-MM-DD) */
    private val dateFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    /** DateTime formatter for DSFinV-K timestamp format */
    private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

    override suspend fun generateExport(request: DsfinvkExportDto.ExportRequestDto): ByteArray {
        logger.info(
            "DsfinvkExportServiceImpl.generateExport: generating DSFinV-K export for period: {} to {}",
            request.startDate,
            request.endDate,
        )

        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            logger.warn("DsfinvkExportServiceImpl.generateExport: invalid export request: {}", e.message)
            throw invalidDateRange(e.message ?: "Invalid export request")
        }

        return try {
            // One read transaction, one snapshot (R6-Q3 (b)): every refusal in base's order, every CSV row and the
            // TAR inputs. The device export, the archive files and the ZIP follow after it (R6-Q1 (A)); the export
            // writes nothing, so nothing after the device call needs protecting from cancellation.
            val rows = tx.run(isolation = Isolation.REPEATABLE_READ) { buildRows(request) }
            val tars = if (request.includeTseTar) tseTarsFor(rows, request.allowMissingTseTar) else emptyList()
            // A provider that blocks in the device IO, or turns a cancellation into a PosException, returns to a
            // cancelled caller: build nothing for it (Decision 7).
            currentCoroutineContext().ensureActive()
            val zipContent = packager(rows, tars)

            val tseStatus = if (tars.isNotEmpty()) "with TSE TAR" else "without TSE TAR"
            logger.info(
                "DsfinvkExportServiceImpl.generateExport: successfully generated DSFinV-K export {} with {} transactions",
                tseStatus,
                rows.transactions.size,
            )
            zipContent
        } catch (e: CancellationException) {
            // The caller is gone: no ERROR, no package, no TSE_UNREACHABLE (Decision 7).
            throw e
        } catch (e: PosException) {
            throw e
        } catch (e: IllegalArgumentException) {
            logger.warn("DsfinvkExportServiceImpl.generateExport: invalid export request: {}", e.message)
            throw invalidDateRange(e.message ?: "Invalid export request")
        } catch (e: Exception) {
            logger.error("DsfinvkExportServiceImpl.generateExport: failed to generate DSFinV-K export", e)
            throw fileGenerationFailed(e.message ?: "Unknown error", e)
        }
    }

    /**
     * The package's rows and TAR inputs (non-suspend; runs inside the export's read transaction). Refuses, in this
     * order, a missing shop (400), an undecodable Kassenmeldung config (500), a serial with `/` or `_` (500), a range
     * without a closing (404) and a closing without tax id (422), all before the period is loaded.
     */
    @OptIn(TestOnlyApi::class)
    private fun buildRows(request: DsfinvkExportDto.ExportRequestDto): DsfinvkPackageRows {
        // Parse dates
        val startDate = LocalDate.parse(request.startDate)
        val endDate = LocalDate.parse(request.endDate)
        val startDateTime = startDate.atTime(0, 0, 0)
        // Exclusive upper bound: atTime(23,59,59) silently dropped closings created in
        // the final sub-second of the range (audit H4).
        val endDateTimeExclusive = endDate.plus(1, DateTimeUnit.DAY).atTime(0, 0, 0)

        // Get shop info
        val shopInfo =
            sources.shops.first()
                ?: throw invalidCashRegisterConfig("No shop info found")

        // Load Kassenmeldung config for serial number and stamm_kassen
        val kassenConfigJson =
            sources.config.getSettingAsString(
                shopInfo.shopId,
                ConfigKey.KASSEN_MELDUNG_CONFIG.key,
            )
        val kassenConfig =
            if (kassenConfigJson == null) {
                // ABSENT config row: no Kassenmeldung has been captured yet. Falling back to
                // the "SN-<shopId>" serial below is register-sanctioned behavior (round-3
                // STAM-5) — keep it, but leave a trail.
                logger.warn(
                    "generateExport: no KASSEN_MELDUNG_CONFIG for shopId={} — falling back to SN-<shopId> as KASSE_SERIENNR",
                    shopInfo.shopId,
                )
                ShopConfigurationDto.KassenMeldungConfigDto()
            } else {
                // PRESENT but undecodable config: silently swapping in a fabricated
                // "SN-<shopId>" serial would corrupt the § 146a-Meldung identity and every
                // file's Z_KASSE_ID join key. Fail the export loudly instead (round-3 STAM-5).
                try {
                    json.decodeFromString<ShopConfigurationDto.KassenMeldungConfigDto>(kassenConfigJson)
                } catch (e: SerializationException) {
                    throw fileGenerationFailed(
                        "KASSEN_MELDUNG_CONFIG exists but cannot be decoded — refusing to export a " +
                            "fabricated KASSE_SERIENNR (round-3 STAM-5)",
                        e,
                    )
                }
            }

        // Use Kassen-Seriennummer as Z_KASSE_ID (stable, never changes)
        val cashRegisterId = kassenConfig.kasseSeriennr.ifBlank { "SN-${shopInfo.shopId}" }

        // m13: Anhang E p. 71 — „Aus technischen Gründen dürfen weder Slash („/") noch
        // Unterstriche („_") in der Seriennummer der Kasse verwendet werden." This value is
        // emitted as both Z_KASSE_ID (the join key across EVERY file) and KASSE_SERIENNR, so
        // one banned character breaks every join in the package. The default generator is
        // safe by construction; this catches a serial that arrived any other way (restored
        // hand-edited backup, direct DB write, a future edit endpoint) at the one point it
        // must pass through — the same fail-loud-on-bad-master-data stance as the country
        // (STAM-6) and fabricated-serial (STAM-5) guards.
        if (cashRegisterId.contains('/') || cashRegisterId.contains('_')) {
            throw fileGenerationFailed(
                "KASSE_SERIENNR '$cashRegisterId' contains a '/' or '_', which Anhang E p. 71 " +
                    "forbids in the register serial — fix the Kassenmeldung master data",
            )
        }

        // The Kassenabschluss (created inside the range) is the unit of export —
        // DSFinV-K is closing-oriented, „auch kalendertagübergreifend" (audit H4).
        //
        // ORDER BY zbon_nummer is load-bearing, not cosmetic: [closingFor] resolves a
        // Vorgang stamped exactly on the instant two consecutive closings share
        // (startTime == previous endTime, so BOTH match its inclusive window) by taking the
        // FIRST covering closing in this list. Without an ORDER BY the database may return
        // the rows in any order it likes — seq scan, index scan on created_at and parallel
        // scan need not agree, and ZBon rows are updated after insert, so page reuse can
        // reorder them — which would make the tie-break, and therefore the Z_NR a boundary
        // Vorgang is exported under, depend on the query plan of the day.
        // Sorted by zbonNummer rather than startTime because the fiscal sequence is unique:
        // two closings CAN share a boundary instant, so a time sort could still tie and
        // hand the decision back to the database. ASC pins the earlier closing as the
        // winner, which is what every realistic plan already produced — this makes the
        // existing behaviour guaranteed, it does not change it (already-delivered packages
        // must keep their bytes). The id breaks a tie no valid data holds (`createdIn`).
        val gatedZBons = reader.closingsOnly(startDateTime, endDateTimeExclusive)

        if (gatedZBons.isEmpty()) {
            throw noDataInRange(request.startDate, request.endDate)
        }

        // Anhang E p. 68: „Es muss entweder die Steuernummer oder die USt-IdNr … angegeben
        // werden (§ 14 Abs. 4 Nr. 2 UStG)." A cashpointclosing.csv row with both empty is
        // formally invalid (round-3 KABS-6) — hard-gate it before any CSV is produced.
        //
        // Round-7 C4: the gate must be evaluated PER EXPORTED CLOSING and through
        // [stammdatenFor] — the same resolution the emitter uses — not against the live
        // shop_info row. Round-5's KABS-2 made the emitter ship the per-closing snapshot
        // while this gate kept reading the live row, so both directions were wrong: a live
        // row with a tax id let a closing whose SNAPSHOT has neither through (the real
        // harm — an invalid package shipped past a green gate), and a cleared live row
        // blocked closings whose snapshot was perfectly fine. The obligation attaches to
        // the bytes that leave the building.
        //
        // This necessarily runs after the closings are resolved, so a range with no
        // closings now reports "no data" rather than the tax-id error — correct, since
        // there is no closing for the requirement to attach to.
        //
        // Both refusals come before the period is loaded: loading reads far more (the
        // accounting port among it), and a failure there must not turn this 422 into a 500.
        requireTaxIds(gatedZBons, shopInfo)

        // The period of exactly the gated closings. The read transaction is one snapshot
        // (REPEATABLE READ), so no closing can be committed between the gate and the load.
        val period = reader.load(gatedZBons)
        val zBons = period.zBons

        // The closings' bills, in id order, with their tenders.
        val billRecords = DsfinvkBill.of(period)

        // Kassenbuch entries and orders belong to a closing via its window — select by
        // the exported closings' windows, NOT by the calendar range. Vorgänge no exported
        // closing covers are excluded: they belong to a future closing (audit H3/H4). The
        // window spans the exported closings, from the earliest start to the latest end.
        // Round-4 KABS-1 rescue: entries written before the createdAt fix carry one frozen
        // table-init instant, which can sit outside the closing window even though the row
        // is explicitly linked to an exported closing. Admit those by zbon_id so their cash
        // cannot vanish from the closing while remaining in cash_per_currency
        // (Kassensturzfähigkeit, Tz 3.3.3 p.30).
        //
        // Round-5 follow-up: admission must follow ATTRIBUTION, not merely overlap it. An
        // entry that CARRIES a zbon_id is attributable only to that closing — if the linked
        // closing is not in this export, the row belongs to a different package and must be
        // excluded here even when its (frozen) createdAt happens to fall inside this
        // export's window. Admitting it by window would emit it under this export's Z_NR
        // while the linked closing's own export emits it again under the true Z_NR: two
        // packages, two different Z_NR, and BON_ID/BON_NR are closing-independent
        // ("KB-$id", BonNrRanges.KASSENBUCH + id), so no cross-package dedup can collapse
        // the duplicate. A day-by-day Kassennachschau export set would double-count cash.
        // Only an UNLINKED entry may be attributed by its covering window. The period selects
        // the entries by exactly this rule (DsfinvkPeriodReader), in id order.
        val kassenbuchEntries = DsfinvkKassenbuchEntry.of(period)

        // Spec 2026-07-09: the Z-Bon aggregate entry is bookkeeping over sales the export
        // already carries from the bills — including it double-counts revenue. Filter it
        // out of ALL FIVE kassenbuch consumers below (drop as a unit → no orphaned KB- ids).
        val exportableKassenbuchEntries = filterExportableKassenbuchEntries(kassenbuchEntries)

        logger.info(
            "DsfinvkExportServiceImpl.generateExport: found {} Kassenbuch entries for DSFinV-K export",
            kassenbuchEntries.size,
        )

        // Select by the RECORDED closing first, exactly as bills, cancellations and
        // Kassenbuch entries are — an order that records its Z-Bon can no longer be lost to
        // window arithmetic. Unlinked legacy rows still come through by window so historical
        // exports are unchanged. The period selects the orders by exactly this rule
        // (DsfinvkPeriodReader.linkedClosingFor), and the cancellations by their Z-Bon, in id order.
        val orders = DsfinvkOrder.of(period)
        val cancellations = DsfinvkCancellation.of(period)

        logger.info(
            "DsfinvkExportServiceImpl.generateExport: found {} Orders and {} Cancellations for DSFinV-K export",
            orders.size,
            cancellations.size,
        )

        // Generate all CSV row DTOs (including Kassenbuch, Order, and Cancellation entries)
        // BON_NR must be unique (and non-zero) within a single Kassenabschluss (M6) — see
        // assignRunningBonNr() below, applied after all four sources are concatenated.
        val unattributedTransactions =
            sortTransactionsForClosing(
                generateTransactions(period, billRecords, zBons, cashRegisterId) +
                    generateKassenbuchTransactions(period, exportableKassenbuchEntries, zBons, cashRegisterId) +
                    generateOrderTransactions(period, orders, zBons, cashRegisterId) +
                    generateCancellationTransactions(period, cancellations, zBons, cashRegisterId),
            )
        // TERMINAL_ID / TERMINAL_SERIENNR (Anhang E p. 85, BKOPF-7/STAM-10): both are
        // derived together from the signing ClientID of each Vorgang, so a Bonkopf
        // TERMINAL_ID can only ever name a slaves.csv row whose TERMINAL_SERIENNR is the
        // ClientID that signed it.
        val terminalAttribution =
            DsfinvkTerminalAttribution.attribute(
                transactions = unattributedTransactions,
                stammTerminals = generateStammTerminals(zBons, cashRegisterId, kassenSources),
                vorgaenge = terminalEvidence(period, period.bills, exportableKassenbuchEntries, orders, cancellations),
            )
        val transactions = terminalAttribution.transactions
        // Round-3 STAM-1: one TSE_ID per physical device that signed ANY exported Vorgang
        // (bills, kassenbuch, orders, cancellations). Keyed by hex-normalized serial so a
        // TSE swap yields two devices instead of old-device rows claiming id 1.
        val linkedTseTransactions =
            period.bills.mapNotNull { tseOf(period, "bill", it.id, it.tseTransactionId) } +
                exportableKassenbuchEntries.mapNotNull {
                    tseOf(period, "Kassenbuch entry", it.header.id, it.header.tseTransactionId)
                } +
                orders.mapNotNull { tseOf(period, "order", it.order.id, it.order.tseTransactionId) } +
                cancellations.mapNotNull { cancellationTseOf(period, it.cancellation) }
        // The SUPERSEDED transactions of the same Vorgänge are exported too — as an extra,
        // unsigned transactions_tse.csv row each — so they must be part of the device set.
        // Built from the entities' LINKED transactions alone, a superseded TANR from a
        // since-replaced TSE got no TSE_ID and no tse.csv entry: a dangling reference.
        // So are the open (STARTED) TANRs an unsigned Vorgang's row names (follow-up 6(b)).
        val exportedTseTransactions =
            linkedTseTransactions + supersededTransactionsForExport(period) +
                period.openStartedByReference.values.flatMap { it.values }
        val tseIdBySerial = buildTseIdBySerial(exportedTseTransactions)
        val transactionsTse =
            generateTransactionsTse(period, period.bills, zBons, cashRegisterId, tseIdBySerial) +
                generateKassenbuchTransactionsTse(period, exportableKassenbuchEntries, zBons, cashRegisterId, tseIdBySerial) +
                generateOrderTransactionsTse(period, orders, zBons, cashRegisterId, tseIdBySerial) +
                generateCancellationTransactionsTse(period, cancellations, zBons, cashRegisterId, tseIdBySerial)
        val bonposPlans = mutableMapOf<Long, org.example.project.export.dsfinvk.builder.BonposLinePlan>()
        // GV and Kassenbuch lines name the terminal their Bon was settled on — the Bon's
        // attributed TERMINAL_ID, so a line never names a terminal its Bonkopf does not.
        val bonTerminalIds = DsfinvkTerminalAttribution.terminalIdsByBonId(transactions)
        // Item lines name the till the item was entered on: the order's signing client, else
        // its recorded terminal — one resolution per order, shared by every line of its items.
        val orderLineTerminals = OrderLineTerminals.of(period)
        val lineItems =
            DsfinvkTerminalAttribution.attributeLines(
                lines =
                    generateLineItems(period, billRecords, zBons, cashRegisterId, bonposPlans, bonTerminalIds, orderLineTerminals) +
                        generateKassenbuchLineItems(exportableKassenbuchEntries, zBons, cashRegisterId, bonTerminalIds) +
                        generateOrderLineItems(period, orders, zBons, cashRegisterId, orderLineTerminals) +
                        generateCancellationLineItems(period, cancellations, zBons, cashRegisterId, orderLineTerminals, bonTerminalIds),
                stammTerminals = terminalAttribution.stammTerminals,
            )
        val lineVats =
            generateLineVats(period, billRecords, zBons, cashRegisterId, bonposPlans) +
                generateAvLineVats(orders, cancellations, exportableKassenbuchEntries, zBons, cashRegisterId)
        val dataPayments =
            generateDataPayments(billRecords, zBons, cashRegisterId) +
                generateAvPayments(orders, cancellations, exportableKassenbuchEntries, zBons, cashRegisterId, period.paymentTypes.values)
        val businessCases =
            generateBusinessCases(period, zBons, cashRegisterId, billRecords) +
                aggregateKassenbuchBusinessCases(exportableKassenbuchEntries, zBons, cashRegisterId)
        // payment.csv and Z_SE_* derive from the SAME datapayment rows the
        // Einzelaufzeichnung carries — closing identity by construction (KABS-2/4).
        val trainingBonIds =
            period.bills
                .asSequence()
                .filter { it.isTraining }
                .map { bonIdForBill(it.id) }
                .toSet()
        val paymentSummaries = generatePaymentSummaries(zBons, cashRegisterId, dataPayments, trainingBonIds)
        val cashPerCurrency = generateCashPerCurrency(zBons, cashRegisterId)

        // Generate Phase 1 & 2 new CSV files
        val allocationGroups = generateAllocationGroups(period, billRecords, zBons, cashRegisterId, orders, cancellations)
        val references =
            generateReferences(
                period,
                billRecords,
                zBons,
                cashRegisterId,
                exportableKassenbuchEntries,
                cancellations,
            )
        val itemAmounts = generateItemAmounts(period, zBons, cashRegisterId, orders, cancellations)
        val subItems = generateSubItems(period, billRecords, zBons, cashRegisterId, bonposPlans)

        // Generate new master data files (HIGH priority compliance)
        val bonkopfUst = generateBonkopfUst(period, billRecords, zBons, cashRegisterId, exportableKassenbuchEntries)
        val stammAbschluss = generateStammAbschluss(zBons, shopInfo, cashRegisterId, transactions, paymentSummaries)
        val stammOrte = generateStammOrte(zBons, shopInfo, cashRegisterId)
        // Round-3 STAM-3: KEINE_UST_ZUORDNUNG is a PER-Kassenabschluss flag (Tz. 3.2.6) —
        // "1" only for the closings whose OWN rows actually used key 7, not blanket-stamped
        // across every register row because one closing in the range used it.
        val key7ZNrs: Set<Long> =
            (
                businessCases
                    .filter { it.ustSchluessel == DsfinvkExportDto.VatKeyMapping.NICHT_ERMITTELBAR }
                    .map { it.zNr } +
                    lineVats
                        .filter { it.ustSchluessel == DsfinvkExportDto.VatKeyMapping.NICHT_ERMITTELBAR }
                        .map { it.zNr }
            ).toSet()
        val stammKassen =
            generateStammKassen(
                zBons,
                shopInfo,
                cashRegisterId,
                kassenConfig,
                keineUstZuordnungZNrs = key7ZNrs,
            )
        // m12: every file that carries a UST_SCHLUESSEL contributes, so the declared
        // catalogue is exactly the used one — same shape as the key7ZNrs scan above.
        val usedVatKeysByZNr: Map<Long, Set<Int>> =
            (
                lineVats.map { it.zNr to it.ustSchluessel } +
                    bonkopfUst.map { it.zNr to it.ustSchluessel } +
                    businessCases.map { it.zNr to it.ustSchluessel } +
                    itemAmounts.map { it.zNr to it.ustSchluessel }
            ).groupBy({ it.first }, { it.second }).mapValues { (_, keys) -> keys.toSet() }
        val stammUst = generateStammUst(zBons, cashRegisterId, usedVatKeysByZNr)
        val stammTse =
            generateStammTse(
                zBons,
                cashRegisterId,
                tseIdBySerial,
                exportedTseTransactions,
                tseIdsByZNr = usedTseIdsByZNr(transactionsTse),
            )
        val stammTerminals = terminalAttribution.stammTerminals

        // The TAR inputs, read in this snapshot: what the TARs must cover, when the POS recorded it, and the
        // registered archives of exactly those devices. The device export and the files come after the commit.
        val required = if (request.includeTseTar) signedTanrsBySerial(exportedTseTransactions) else emptyMap()
        val recordedAt: Map<Pair<String, Long>, LocalDateTime?> =
            if (required.isEmpty()) {
                emptyMap()
            } else {
                exportedTseTransactions
                    .mapNotNull { signed -> signed.transactionNumber?.let { (tseSerialKey(signed).uppercase() to it) to signed.startTime } }
                    .toMap()
            }
        val archivesBySerial = required.keys.associateWith { sources.archives.findBySerial(it) }

        return DsfinvkPackageRows(
            transactions = transactions,
            transactionsTse = transactionsTse,
            lineItems = lineItems,
            lineVats = lineVats,
            dataPayments = dataPayments,
            businessCases = businessCases,
            paymentSummaries = paymentSummaries,
            cashPerCurrency = cashPerCurrency,
            allocationGroups = allocationGroups,
            references = references,
            itemAmounts = itemAmounts,
            subItems = subItems,
            bonkopfUst = bonkopfUst,
            stammAbschluss = stammAbschluss,
            stammOrte = stammOrte,
            stammKassen = stammKassen,
            stammUst = stammUst,
            stammTse = stammTse,
            stammTerminals = stammTerminals,
            shopName = shopInfo.shopName,
            startDate = request.startDate,
            endDate = request.endDate,
            required = required,
            recordedAt = recordedAt,
            archivesBySerial = archivesBySerial,
        )
    }

    /**
     * The device TAR followed by the archives that complete it, fetched after the read transaction; empty when the
     * device export fails or does not cover the period and [allowMissingTseTar] lets the package ship without TSE data.
     */
    private suspend fun tseTarsFor(
        rows: DsfinvkPackageRows,
        allowMissingTseTar: Boolean,
    ): List<TseTarFile> {
        logger.info("DsfinvkExportServiceImpl.generateExport: TSE TAR export requested")
        return try {
            val (data, fileName) = fetchTseTarExport()
            // The device call may return normally to a cancelled caller (a blocking export never sees it).
            currentCoroutineContext().ensureActive()
            // Checklist 28.4: a reachable but wrong or empty device answers with a valid
            // TAR that verifies clean and covers nothing. Refuse it like an unreachable
            // one — including the allowMissingTseTar opt-out below, which then ships the
            // package WITHOUT a TAR rather than with a misleading one. Entries an
            // export-and-delete erased are covered by the registered archive (rt14).
            val tars = tarsCoveringPeriod(TseTarFile(fileName, data), rows)
            logger.info(
                "DsfinvkExportServiceImpl.generateExport: TSE TAR export retrieved successfully: {} ({} bytes)",
                fileName,
                data.size,
            )
            tars
        } catch (e: PosException) {
            // A provider may wrap the caller's cancellation into a PosException (LocalTseAdminProvider.runOperation):
            // a cancelled caller never takes the opt-out below.
            currentCoroutineContext().ensureActive()
            if (!allowMissingTseTar) {
                // H10: silently shipping a DSFinV-K package without the requested TSE
                // data made operators believe the export was complete.
                throw e
            }
            // Explicitly requested: operator takes responsibility for shipping
            // WITHOUT the TSE data (must deliver the TAR separately).
            logger.warn(
                "DsfinvkExportServiceImpl.generateExport: TSE TAR export failed ({}) — continuing WITHOUT TSE data as explicitly allowed",
                e.message,
            )
            emptyList()
        }
    }

    /**
     * Round-3 CONT-2: the half-open `[startDateTime, endDateTimeExclusive)` window used to
     * select closings. `/export`, `/validate` and `/statistics` MUST all use the same bound so
     * validate/statistics report exactly the closings export would ship — the old inclusive
     * `atTime(23,59,59)` bound silently dropped closings created in the final sub-second of the
     * range (audit H4).
     */
    private fun closingWindowFor(
        startDate: String,
        endDate: String,
    ): Pair<LocalDateTime, LocalDateTime> {
        val start = LocalDate.parse(startDate)
        val end = LocalDate.parse(endDate)
        return start.atTime(0, 0, 0) to end.plus(1, DateTimeUnit.DAY).atTime(0, 0, 0)
    }

    @OptIn(TestOnlyApi::class)
    override suspend fun validateExportData(
        startDate: String,
        endDate: String,
    ): DsfinvkExportDto.ValidationResultDto {
        logger.info("DsfinvkExportServiceImpl.validateExportData: validating DSFinV-K export data for period: {} to {}", startDate, endDate)

        return try {
            tx.run(isolation = Isolation.REPEATABLE_READ) {
                // Parse dates — same half-open window as generateExport (round-3 CONT-2).
                val (startDateTime, endDateTimeExclusive) = closingWindowFor(startDate, endDate)

                val errors = mutableListOf<String>()
                val warnings = mutableListOf<String>()

                // The export's shop pick: the lowest shop_id.
                val shopInfo = sources.shops.first()

                // Check for Z-reports in range: the closings the export would ship.
                val zBons = reader.closingsOnly(startDateTime, endDateTimeExclusive)

                if (zBons.isEmpty()) {
                    errors.add("No Z-reports found in the specified date range")
                }

                // KABS-6: pre-export mirror of the generateExport hard gate — a Kassenabschluss
                // must carry either a Steuernummer or a USt-IdNr (§ 14 Abs. 4 Nr. 2 UStG). Surface
                // it here so operators see it before attempting an export that would 422.
                //
                // Round-7 C4 (rule R2): this mirror is evaluated exactly like the gate — per
                // exported closing, via [stammdatenFor] — and must stay that way. A pre-flight
                // check that disagrees with the export it precedes is worse than none: it either
                // green-lights an invalid package or blocks a valid one, and in both cases the
                // operator learns the truth only from the 422.
                if (shopInfo != null) {
                    // The gate itself, over the same closings and shop.
                    val untaxedClosings = closingsMissingTaxId(zBons, shopInfo)
                    if (untaxedClosings.isNotEmpty()) {
                        errors.add(missingTaxIdMessage(untaxedClosings))
                    }
                }

                val zBonIds = zBons.map { it.id }

                // Check for bills
                val bills = sources.bills.byZBons(zBonIds)

                // Count missing TSE signatures across EVERY kind the export carries, not just
                // bills: over a real period this reported 5 while transactions_tse.csv came out
                // with 15 non-empty TSE_TA_FEHLER rows — 5 bills, 5 Kassenbuch entries, 2 orders
                // and 3 cancellations (E2E-2026-09-20 #11). Selected by the RECORDED closing, the
                // primary selector the export itself uses for each kind; an unlinked row that the
                // export would still pick up by window is not counted here, so the tally never
                // over-reports a period the export would ship clean.
                val missingSignatures =
                    MissingSignatureTally(
                        bills = bills.count { it.tseTransactionId == null },
                        orders = sources.orders.byZBons(zBonIds).count { it.tseTransactionId == null },
                        // Only the rows the export itself carries: the Z-Bon's aggregate entry and the
                        // entries of a non-fiscal book are dropped from the CSV, and the aggregate has no
                        // TSE transaction by design (NOT_APPLICABLE) — counting it warned about a
                        // signature that never existed on every closing (QA finding NF-3).
                        kassenbuchEntries = exportableEntriesLinkedTo(zBonIds).count { it.tseTransactionId == null },
                        cancellations = sources.cancellations.byZBons(zBonIds).count { it.tseTransactionId == null },
                    )
                val missingTseCount = missingSignatures.total
                missingSignatures.warning()?.let { warnings.add(it) }

                // Count bills that should carry VAT details but don't. A Forderungsausgleich and a
                // storno of such a sale carry none BY DESIGN; counting them warned "N bills are missing VAT breakdown details"
                // on a package that reconciles (E2E 2026-09-20 observation). Which bills must carry
                // rows is defined once, in BillVatRowExpectation.
                val vatRows = sources.vatDetails.byBills(bills.map { it.id })
                val reversed = stornoOriginalsOf(bills)
                val originalOf = { bill: BillRecord ->
                    val originalId = checkNotNull(bill.deletedBillId)
                    reversed[originalId] ?: error("bill $originalId (reversed by bill ${bill.id}) not found")
                }
                val billsWithoutVat =
                    bills.count { BillVatRowExpectation.requiresVatRows(it, originalOf) && vatRows[it.id].isNullOrEmpty() }
                if (billsWithoutVat > 0) {
                    warnings.add("$billsWithoutVat bills are missing VAT breakdown details")
                }

                // Check for unclosed Z-reports (this would be unusual, but check anyway)
                val unclosedCount = zBons.count { it.endTime == it.startTime }

                val isValid = errors.isEmpty()
                // Round-7 D1: only a HARD error blocks the export; warnings never do. The old
                // `errors.isEmpty() || warnings.isNotEmpty()` reported canExport = true whenever ANY
                // warning was present — so a package with a missing tax id or a missing TSE
                // signature (hard errors) plus one unrelated warning green-lit an invalid export,
                // and an operator trusting the pre-flight shipped it. `canExport` is exactly „no hard
                // error", i.e. errors.isEmpty(); the „export despite warnings" UX is the
                // `canExport && !isValid` case (warnings present, no errors), which still holds.
                val canExport = errors.isEmpty()

                DsfinvkExportDto.ValidationResultDto(
                    isValid = isValid,
                    canExport = canExport,
                    errors = errors,
                    warnings = warnings,
                    missingTseCount = missingTseCount,
                    unclosedZBonCount = unclosedCount,
                    dateRange = "$startDate to $endDate",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PosException) {
            throw e
        } catch (e: IllegalArgumentException) {
            logger.warn("DsfinvkExportServiceImpl.validateExportData: invalid date format: {}", e.message)
            throw invalidDateRange(e.message ?: "Invalid date format")
        } catch (e: Exception) {
            logger.error("DsfinvkExportServiceImpl.validateExportData: failed to validate DSFinV-K export data", e)
            throw exportInternal("validate failed: ${e.message}", e)
        }
    }

    override suspend fun getExportStatistics(
        startDate: String,
        endDate: String,
    ): DsfinvkExportDto.ExportStatisticsDto {
        logger.info(
            "DsfinvkExportServiceImpl.getExportStatistics: getting DSFinV-K export statistics for period: {} to {}",
            startDate,
            endDate,
        )

        return try {
            tx.run(isolation = Isolation.REPEATABLE_READ) {
                // Parse dates — same half-open window as generateExport (round-3 CONT-2).
                val (startDateTime, endDateTimeExclusive) = closingWindowFor(startDate, endDate)

                // Count Z-reports
                val zBons = reader.closingsOnly(startDateTime, endDateTimeExclusive)

                // Count bills/transactions
                val bills = sources.bills.byZBons(zBons.map { it.id })

                val billIds = bills.map { it.id }

                // Count line items
                val lineItemCount = sources.orderItems.byBills(billIds).size

                // Count payments, in id order (the order the currencies are listed in)
                val payments =
                    sources.payments
                        .byBills(billIds)
                        .values
                        .flatten()
                        .sortedBy { it.id }

                // Count TSE transactions
                val tseCount = bills.count { it.tseTransactionId != null }

                // The closings' own figures, summed — never re-derived from the bills. The preview is
                // labelled "Gesamtumsatz" beside the Z-Bons it counts, so it must read what those
                // Z-Bons say: Umsatz after promotions incl. the owner tip, without Stornos, cancelled
                // originals, training bills or receivable clearings. Σ billAmount + owner tips over
                // every bill showed 287,90 against the Z-Bon's 258,52 (admin17 NOTE-12): before the
                // Rabatte, and with a cancelled sale's own figure riding on its Storno. Display only:
                // nothing here is written into the export files.
                val totalRevenue = zBons.sumOf { it.totalPosRevenue }
                val totalVat = zBons.flatMap { sources.summaries.taxGroupsOf(it.id) }.sumOf { it.vatAmount }

                // Get currencies
                val currencies = payments.map { it.currency }.distinct()

                DsfinvkExportDto.ExportStatisticsDto(
                    totalZBons = zBons.size,
                    totalTransactions = bills.size,
                    totalLineItems = lineItemCount,
                    totalPayments = payments.size,
                    totalTseTransactions = tseCount,
                    totalRevenue = totalRevenue.toDecimalString(),
                    totalVatAmount = totalVat.toDecimalString(),
                    currenciesIncluded = currencies,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PosException) {
            throw e
        } catch (e: IllegalArgumentException) {
            logger.warn("DsfinvkExportServiceImpl.getExportStatistics: invalid date format: {}", e.message)
            throw invalidDateRange(e.message ?: "Invalid date format")
        } catch (e: Exception) {
            logger.error("DsfinvkExportServiceImpl.getExportStatistics: failed to get DSFinV-K export statistics", e)
            throw exportInternal("statistics failed: ${e.message}", e)
        }
    }

    /**
     * The Kassenbuch entries the closings [zBonIds] record (`zbon_id`) that the export carries: no Z-Bon aggregate entry
     * and no entry of a non-fiscal book (the period's rule). An entry the export admits only by its window is not
     * among them, so `/validate` never warns about a signature the export may not ship.
     */
    private fun exportableEntriesLinkedTo(zBonIds: List<Long>): List<KassenbuchHeaderRecord> {
        val entries = sources.kassenbuch.findHeaders(sources.kassenbuch.idsOfZBons(zBonIds)).values
        val fiscalBook = sources.books.findByIds(entries.map { it.cashBookId }.distinct()).mapValues { it.value.isFiscal }
        return entries.filter { DsfinvkPeriodReader.isExportableKassenbuchEntry(it.isZbonAggregate, fiscalBook[it.cashBookId] == true) }
    }

    /** [bills] and every bill a Storno among them reverses (`deleted_bill_id`), followed to the end, keyed by id. */
    private fun stornoOriginalsOf(bills: List<BillRecord>): Map<Long, BillRecord> {
        val known = bills.associateByTo(HashMap()) { it.id }
        var missing = bills.mapNotNull { it.deletedBillId }.filterNot { it in known }.distinct()
        while (missing.isNotEmpty()) {
            val round = sources.bills.byIds(missing)
            round.forEach { known[it.id] = it }
            missing = round.mapNotNull { it.deletedBillId }.filterNot { it in known }.distinct()
        }
        return known
    }

    /** The export's tax-id gate (KABS-6, round-7 C4): refuses with 422 when a closing of [zBons] carries no tax id. */
    private fun requireTaxIds(
        zBons: List<ZBonRecord>,
        shopInfo: ShopInfoRecord,
    ) {
        val untaxedClosings = closingsMissingTaxId(zBons, shopInfo)
        if (untaxedClosings.isNotEmpty()) {
            throw missingTaxId(untaxedClosings)
        }
    }

    // ============================================
    // TSE TAR Export Integration
    // ============================================

    /**
     * Fetches the TSE TAR export (TR-03153 export interface) through the mode-aware
     * [TseAdminProvider] — local WORM device or remote TSE server, whichever is configured
     * (audit H10: the old raw-HTTP path silently produced exports WITHOUT TSE data in
     * local-TSE deployments).
     *
     * The DSFinV-K package ships the FULL device TAR (never a time-filtered slice) because
     * closings are cross-midnight-capable, so no calendar window is ever exactly right
     * (CONT-1) — a full export always covers every closing by construction.
     *
     * Historically there was a second reason (round-3 TSER-1): the time-filtered WormAPI call
     * is client-filtered, and pos-tse supplied a synthetic maintenance clientId, so a filtered
     * TAR carried no fiscal log messages at all. That cause is gone — pos-tse's filtered exports
     * now cover all clients (F69) — but the decision stands on CONT-1 alone. Recorded so the obsolete premise
     * is not mistaken for a live one, and so nobody "restores" filtered exports on the
     * strength of the fix.
     *
     * Note that on TSE 2.0 filtered exports fail outright regardless: the hardware dropped
     * them, and the ERS must filter the TAR itself.
     *
     * @return Pair of TAR file bytes and filename
     * @throws PosException when no provider is configured or the export fails.
     */
    private suspend fun fetchTseTarExport(): Pair<ByteArray, String> {
        val provider =
            tseAdminProvider
                ?: throw tseTarUnavailable("TSE admin provider not configured")
        return try {
            val exportResult =
                provider.exportFull(
                    outputPath = "exports/dsfinvk_tse",
                )

            if (!exportResult.success) {
                logger.error("DsfinvkExportServiceImpl.fetchTseTarExport: TSE export failed: {}", exportResult.message)
                throw tseTarUnavailable("TSE export failed: ${exportResult.message}")
            }

            val filePath = exportResult.filePath
            if (filePath.isNullOrBlank()) {
                logger.error("DsfinvkExportServiceImpl.fetchTseTarExport: TSE export returned no file path")
                throw fileGenerationFailed("TSE export returned no file path")
            }

            // Read the TAR file
            val tarFile = File(filePath)
            if (!tarFile.exists()) {
                logger.error("DsfinvkExportServiceImpl.fetchTseTarExport: TSE TAR file not found at: {}", filePath)
                throw fileGenerationFailed("TSE TAR file not found at: $filePath")
            }

            val tarBytes = tarFile.readBytes()
            val fileName = exportResult.fileName ?: tarFile.name

            // Clean up the temporary file
            try {
                tarFile.delete()
            } catch (e: Exception) {
                logger.warn("DsfinvkExportServiceImpl.fetchTseTarExport: failed to delete temporary TSE TAR file: {}", filePath, e)
            }

            logger.info(
                "DsfinvkExportServiceImpl.fetchTseTarExport: successfully fetched TSE TAR export: {} ({} bytes)",
                fileName,
                tarBytes.size,
            )
            Pair(tarBytes, fileName)
        } catch (e: CancellationException) {
            // A cancelled request is not an unreachable TSE (Decision 7).
            throw e
        } catch (e: PosException) {
            throw e
        } catch (e: Exception) {
            logger.error("DsfinvkExportServiceImpl.fetchTseTarExport: failed to fetch TSE TAR export", e)
            throw tseTarUnavailable("TSE TAR export failed: ${e.message}", e)
        }
    }

    /**
     * Checklist 28.4: the TARs shipped must hold every signed transaction the package references.
     *
     * The export reads the ATTACHED device's TAR and, where that does not reach back far enough, the
     * registered export-and-delete archives ([TseTarAssembly]). A period signed by another device — a
     * swap, a virtual TSE restarted without its in-memory log — is covered only by that device's
     * registered archive; otherwise the refusal names its serial. A package with no signed
     * transaction needs nothing and is not checked, which also keeps every covered package
     * byte-identical: this only reads the TARs.
     *
     * @return the device TAR followed by the archives needed to cover the period
     * @throws PosException [PosErrorCode.TSE_EXPORT_INCOMPLETE] (409) naming each uncovered device and range.
     */
    private fun tarsCoveringPeriod(
        device: TseTarFile,
        rows: DsfinvkPackageRows,
    ): List<TseTarFile> = tseTarAssembly.assemble(device, rows.required, rows.archivesBySerial) { serial, tanr -> rows.recordedAt[serial to tanr] }

    /**
     * The TANRs a device actually signed for this package, by upper-case hex serial. Only NORMAL,
     * FINISHED rows with a signature: a STARTED row awaits late signing, a SUPERSEDED one is exported
     * unsigned, and a SIMULATION row never touched a device.
     */
    private fun signedTanrsBySerial(transactions: List<TseTransactionRecord>): Map<String, Set<Long>> =
        transactions
            .asSequence()
            .filter {
                it.tseMode == TseMode.NORMAL &&
                    it.state == TseTransactionState.FINISHED &&
                    !it.signature.isNullOrBlank()
            }.mapNotNull { tx ->
                val tanr = tx.transactionNumber ?: return@mapNotNull null
                val serial = tseSerialKey(tx).uppercase()
                if (serial.isBlank()) null else serial to tanr
            }.groupBy({ it.first }, { it.second })
            .mapValues { (_, tanrs) -> tanrs.toSet() }

    private fun tseTarUnavailable(
        msg: String,
        cause: Throwable? = null,
    ) = PosException(
        PosErrorCode.TSE_UNREACHABLE,
        HttpStatusCode.ServiceUnavailable,
        "TSE TAR export unavailable: $msg — retry when the TSE is reachable, or request the " +
            "export with allowMissingTseTar=true to explicitly ship WITHOUT TSE data",
        cause = cause,
    )

    // ============================================
    // PosException helpers (Stage B PosError migration)
    // ============================================

    private fun invalidDateRange(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            "DSFinV-K invalid date range: $msg",
        )

    /**
     * KABS-6: a Kassenabschluss must carry either a Steuernummer or a USt-IdNr
     * (§ 14 Abs. 4 Nr. 2 UStG, Anhang E p. 68). Shared by the generateExport hard gate and the
     * validateExportData pre-export check, which surfaces the same [missingTaxIdMessage] text as
     * an error — both computed from [closingsMissingTaxId], so they cannot disagree.
     */
    private fun missingTaxId(zNrs: List<Long>) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.UnprocessableEntity,
            missingTaxIdMessage(zNrs),
        )

    private fun invalidCashRegisterConfig(msg: String) =
        PosException(
            PosErrorCode.INVALID_REQUEST,
            HttpStatusCode.BadRequest,
            "DSFinV-K invalid cash register config: $msg",
        )

    private fun noDataInRange(
        startDate: String,
        endDate: String,
    ) = PosException(
        PosErrorCode.RESOURCE_NOT_FOUND,
        HttpStatusCode.NotFound,
        "DSFinV-K export found no data in range $startDate..$endDate",
    )

    private fun exportInternal(
        msg: String,
        cause: Throwable? = null,
    ) = PosException(
        PosErrorCode.INTERNAL_ERROR,
        HttpStatusCode.InternalServerError,
        "DSFinV-K export internal error: $msg",
        cause = cause,
    )

    // ============================================
    // Test hand-overs: thin delegates to the producers
    // ============================================

    /** Delegates to [DsfinvkLineItemRows.rabattLabel]. */
    @TestOnlyApi
    fun rabattLabel(discountFactor: BigDecimal): String = DsfinvkLineItemRows.rabattLabel(discountFactor)

    /** Delegates to [DsfinvkLineItemRows.generateLineItems]. */
    @TestOnlyApi
    fun generateLineItems(
        period: DsfinvkPeriod,
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        plans: MutableMap<Long, org.example.project.export.dsfinvk.builder.BonposLinePlan>? = null,
        bonTerminalIds: Map<String, String> = emptyMap(),
        orderLineTerminals: OrderLineTerminals = OrderLineTerminals.of(period),
    ): List<DsfinvkExportDto.BonposRowDto> =
        DsfinvkLineItemRows.generateLineItems(period, bills, zBons, cashRegisterId, plans, bonTerminalIds, orderLineTerminals)

    /** Delegates to [DsfinvkVatRows.generateAvLineVats]. */
    @TestOnlyApi
    fun generateAvLineVats(
        orders: List<DsfinvkOrder>,
        cancellations: List<DsfinvkCancellation>,
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.BonposUstRowDto> = DsfinvkVatRows.generateAvLineVats(orders, cancellations, kassenbuchEntries, zBons, cashRegisterId)

    /** Delegates to [DsfinvkPaymentRows.generateDataPayments]. */
    @TestOnlyApi
    fun generateDataPayments(
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.BonkopfZahlartenRowDto> = DsfinvkPaymentRows.generateDataPayments(bills, zBons, cashRegisterId)

    /** Delegates to [DsfinvkPaymentRows.generateAvPayments]. */
    @TestOnlyApi
    fun generateAvPayments(
        orders: List<DsfinvkOrder>,
        cancellations: List<DsfinvkCancellation>,
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        paymentTypes: Collection<PaymentTypeRecord>,
    ): List<DsfinvkExportDto.BonkopfZahlartenRowDto> =
        DsfinvkPaymentRows.generateAvPayments(orders, cancellations, kassenbuchEntries, zBons, cashRegisterId, paymentTypes)

    /** Delegates to [DsfinvkPaymentRows.cashTenderName]. */
    internal fun cashTenderName(paymentTypes: Collection<PaymentTypeRecord>): String = DsfinvkPaymentRows.cashTenderName(paymentTypes)

    /** Delegates to [DsfinvkBusinessCaseRows.generateBusinessCases]. */
    @TestOnlyApi
    fun generateBusinessCases(
        period: DsfinvkPeriod,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        bills: List<DsfinvkBill> = DsfinvkBill.of(period),
    ): List<DsfinvkExportDto.ZGvTypRowDto> = DsfinvkBusinessCaseRows.generateBusinessCases(period, zBons, cashRegisterId, bills)

    /** Delegates to [DsfinvkPaymentRows.generatePaymentSummaries]. */
    @TestOnlyApi
    fun generatePaymentSummaries(
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        dataPayments: List<DsfinvkExportDto.BonkopfZahlartenRowDto>,
        trainingBonIds: Set<String>,
    ): List<DsfinvkExportDto.ZZahlartRowDto> = DsfinvkPaymentRows.generatePaymentSummaries(zBons, cashRegisterId, dataPayments, trainingBonIds)

    /** Delegates to [DsfinvkKassenbuchRows.filterExportableKassenbuchEntries]. */
    @TestOnlyApi
    fun filterExportableKassenbuchEntries(entries: List<DsfinvkKassenbuchEntry>): List<DsfinvkKassenbuchEntry> =
        DsfinvkKassenbuchRows.filterExportableKassenbuchEntries(entries)

    /** Delegates to [DsfinvkKassenbuchRows.generateKassenbuchLineItems]. */
    @TestOnlyApi
    fun generateKassenbuchLineItems(
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        bonTerminalIds: Map<String, String> = emptyMap(),
    ): List<DsfinvkExportDto.BonposRowDto> = DsfinvkKassenbuchRows.generateKassenbuchLineItems(kassenbuchEntries, zBons, cashRegisterId, bonTerminalIds)

    /** Delegates to [DsfinvkKassenbuchRows.aggregateKassenbuchBusinessCases]. */
    @TestOnlyApi
    fun aggregateKassenbuchBusinessCases(
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.ZGvTypRowDto> = DsfinvkKassenbuchRows.aggregateKassenbuchBusinessCases(kassenbuchEntries, zBons, cashRegisterId)

    /** Delegates to [DsfinvkKassenbuchRows.appendKassenbuchBonkopfUst]. */
    @TestOnlyApi
    fun appendKassenbuchBonkopfUst(
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        result: MutableList<DsfinvkExportDto.BonkopfUstRowDto>,
    ) = DsfinvkKassenbuchRows.appendKassenbuchBonkopfUst(kassenbuchEntries, zBons, cashRegisterId, result)

    /** Delegates to [DsfinvkFormatting.deriveTseSerialHashHex]. */
    @TestOnlyApi
    fun deriveTseSerialHashHex(publicKeyBase64: String?): String? = DsfinvkFormatting.deriveTseSerialHashHex(publicKeyBase64)
}
