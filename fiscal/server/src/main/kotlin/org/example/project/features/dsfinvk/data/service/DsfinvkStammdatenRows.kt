package org.example.project.features.dsfinvk.data.service

import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.export.dsfinvk.model.StammTseCertificate
import org.example.project.features.dsfinvk.data.service.DsfinvkExportErrors.fileGenerationFailed
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.deriveTseSerialHashHex
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDate
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDateTime
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.zBon.domain.KassenStammdatenSnapshot
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.formatter.serialHex
import org.example.project.utils.formatter.toDecimalString
import org.slf4j.LoggerFactory
import java.math.BigDecimal

/** `yyyy-MM-dd` — the date part of an ISO date-time such as a transaction's `BON_START`. */
private const val DATE_PREFIX_LENGTH = 10

/**
 * The DSFinV-K Stammdaten rows (Stamm_Abschluss, Orte, Kassen, USt, TSE, Terminals) and the closing tax-id check.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkStammdatenRows {
    private val logger = LoggerFactory.getLogger(DsfinvkExportServiceImpl::class.java)

    /**
     * The shop master data that applies to ONE Kassenabschluss — DSFinV-K Tz. 3.2 (p.23):
     * „Werden Änderungen an den … Stammdaten vorgenommen, ist zuvor automatisch ein Abschluss zu
     * erstellen" (audit KABS-2).
     *
     * Fields are already in export form: [plz] is padded to 5 digits, [land] is still the RAW
     * country string and must go through `toIsoAlpha3Country` at the emit site — exactly as the
     * live-row path did, so a snapshotted and a fallback closing produce identical bytes for
     * identical data.
     */
    private data class ClosingStammdaten(
        val name: String,
        val strasse: String,
        val plz: String,
        val ort: String,
        val land: String,
        val stNr: String?,
        val ustId: String?,
    )

    /**
     * Resolves the Stammdaten for [zBon]: its own snapshot when present, else the LIVE
     * [shopInfo] row.
     *
     * The fallback is load-bearing, not a convenience. Closings created before V95 have no
     * snapshot, and NULL is the honest representation — we cannot reconstruct what the shop data
     * was at those closings, and stamping today's values on them would fabricate history. Falling
     * back preserves exactly the pre-fix behaviour for those rows while every new closing becomes
     * stable.
     *
     * [ZBonRecord.stammName] is the discriminator: it is non-null exactly when a snapshot was taken.
     *
     * Used by BOTH [generateStammAbschluss] and [generateStammOrte] — the only two producers that
     * emit shop master data per Z_NR. Leaving either on the live row would reintroduce the finding
     * in the file that was missed.
     */
    private fun stammdatenFor(
        zBon: ZBonRecord,
        shopInfo: ShopInfoRecord,
    ): ClosingStammdaten {
        val snapshotName =
            zBon.stammName
                ?: return ClosingStammdaten(
                    name = shopInfo.shopName,
                    strasse = shopInfo.shopAddress,
                    plz = shopInfo.zipCode.toString().padStart(5, '0'),
                    ort = shopInfo.shopCity,
                    land = shopInfo.shopCountry,
                    stNr = shopInfo.shopTaxNumber,
                    ustId = shopInfo.ustIdNr,
                )
        return ClosingStammdaten(
            name = snapshotName,
            strasse = zBon.stammStrasse ?: "",
            plz = zBon.stammPlz ?: shopInfo.zipCode.toString().padStart(5, '0'),
            ort = zBon.stammOrt ?: "",
            land = zBon.stammLand ?: shopInfo.shopCountry,
            stNr = zBon.stammStnr,
            ustId = zBon.stammUstId,
        )
    }

    /**
     * Round-7 C4 — the Z_NR of every exported closing whose RESOLVED Stammdaten carry neither a
     * Steuernummer nor a USt-IdNr (Anhang E p. 68, § 14 Abs. 4 Nr. 2 UStG).
     *
     * Deliberately routed through [stammdatenFor], the same resolution [generateStammAbschluss]
     * and [generateStammOrte] use to EMIT those fields. Re-deriving the fallback here would create
     * a second reading of one fiscal fact, which is precisely how the gate and the emitter drifted
     * apart in the first place: round-5's KABS-2 changed what the package emits without changing
     * what the gate validates.
     *
     * A pre-snapshot closing ([ZBonRecord.stammName] == null) therefore keeps falling back to the live
     * row here exactly as it does in the emitted CSV — same verdict, same values.
     */
    internal fun closingsMissingTaxId(
        zBons: List<ZBonRecord>,
        shopInfo: ShopInfoRecord,
    ): List<Long> =
        zBons
            .filter { zBon ->
                val stammdaten = stammdatenFor(zBon, shopInfo)
                stammdaten.stNr.isNullOrBlank() && stammdaten.ustId.isNullOrBlank()
            }.map { it.zbonNummer }
            .sorted()

    /**
     * Generates stamm_abschluss.csv row DTOs from Z-reports and shop info.
     *
     * Per DSFinV-K spec 3.2.1: Closing master data with company information.
     *
     * `Z_START_ID`/`Z_ENDE_ID` = "Erste/Letzte BON_ID im Abschluss" — this spans EVERY
     * transaction type emitted for the closing (bills, orders, cancellations, Kassenbuch
     * entries), not just bills (Task 19 / M7), ordered chronologically (`BON_START`, tie-breaks
     * `BON_ENDE` then `BON_ID`) exactly like [sortTransactionsForClosing].
     */
    internal fun generateStammAbschluss(
        zBons: List<ZBonRecord>,
        shopInfo: ShopInfoRecord,
        cashRegisterId: String,
        transactions: List<DsfinvkExportDto.BonkopfRowDto>,
        paymentSummaryRows: List<DsfinvkExportDto.ZZahlartRowDto>,
    ): List<DsfinvkExportDto.StammAbschlussRowDto> =
        zBons.map { zBon ->
            val zBonTransactions =
                transactions
                    .filter { it.zNr == zBon.zbonNummer }
                    .sortedWith(compareBy({ it.bonStart }, { it.bonEnde }, { it.bonId }))

            val firstBonId = zBonTransactions.firstOrNull()?.bonId ?: ""
            val lastBonId = zBonTransactions.lastOrNull()?.bonId ?: ""

            // Z_SE_ZAHLUNGEN = Σ of ALL payment.csv rows of the closing, Z_SE_BARZAHLUNGEN =
            // Σ of its Bar rows — computed from the very rows payment.csv emits (which in turn
            // derive from datapayment), so the closing identity holds by construction (KABS-2/4).
            val stammdaten = stammdatenFor(zBon, shopInfo)
            val closingRows = paymentSummaryRows.filter { it.zNr == zBon.zbonNummer }
            val totalPayments = closingRows.sumOf { BigDecimal(it.zZahlartBetrag) }
            val cashPayments =
                closingRows
                    .filter { it.zahlartTyp == DsfinvkExportDto.PaymentTypes.BAR }
                    .sumOf { BigDecimal(it.zZahlartBetrag) }

            DsfinvkExportDto.StammAbschlussRowDto(
                zKasseId = cashRegisterId,
                zErstellung = formatDateTime(zBon.createdAt),
                zNr = zBon.zbonNummer,
                // Round-3 CONT-3/KABS-7: Z_BUCHUNGSTAG is the trading-day deviation marker —
                // populated only when the closing's business happened on a different day from its
                // creation (an after-midnight closing books to the previous trading day). A
                // same-day closing needs no override and leaves it empty.
                //
                // The trading day is the day of the closing's OWN earliest Bon. It used to be
                // `zBon.startTime`, which is not when this closing's business began but when the
                // PREVIOUS closing ended: for a shop that closes every evening that is yesterday,
                // and after a closed day the day before that. Every ordinary evening closing was
                // therefore exported as the previous day — 136 of the 140 closings in the
                // production archive, e.g. Z 137 created 09.09. declared as trading day 08.09.,
                // a day that already had its own closing (E2E-2026-09-22 R3-2).
                //
                // A closing with no transactions at all claims nothing: no Bon, no trading day.
                zBuchungstag =
                    zBonTransactions
                        .firstOrNull()
                        ?.bonStart
                        ?.take(DATE_PREFIX_LENGTH)
                        ?.takeIf { it != formatDate(zBon.createdAt) } ?: "",
                taxonomieVersion = "2.4",
                zStartId = firstBonId,
                zEndeId = lastBonId,
                // Per-closing snapshot when this closing has one, else the live row (KABS-2).
                name = stammdaten.name,
                strasse = stammdaten.strasse,
                // German PLZ are 5 digits; the INTEGER column drops leading zeros (Dresden
                // 01067 → 1067) — padded at snapshot time, and at the export seam for the
                // fallback path (audit STAM-9/KABS-10).
                plz = stammdaten.plz,
                ort = stammdaten.ort,
                land = toIsoAlpha3Country(stammdaten.land),
                stNr = stammdaten.stNr,
                // STNR and USTID are ALTERNATIVES: a Steuernummer (12/345/67890) is NOT a
                // § 27a USt-IdNr (DE + 9 digits) — never copy it here (audit STAM-8/KABS-9).
                ustId = stammdaten.ustId,
                zSeZahlungen = totalPayments.toDecimalString(),
                zSeBarzahlungen = cashPayments.toDecimalString(),
            )
        }

    /**
     * Generates stamm_orte.csv row DTOs from shop info.
     *
     * Per DSFinV-K spec 3.2.2: Business location information.
     */
    internal fun generateStammOrte(
        zBons: List<ZBonRecord>,
        shopInfo: ShopInfoRecord,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.StammOrteRowDto> =
        zBons.map { zBon ->
            // Same per-closing snapshot as cashpointclosing.csv — both Stamm producers or
            // neither, else a shop edit still rewrites a delivered closing in this file (KABS-2).
            val stammdaten = stammdatenFor(zBon, shopInfo)
            DsfinvkExportDto.StammOrteRowDto(
                zKasseId = cashRegisterId,
                zErstellung = formatDateTime(zBon.createdAt),
                zNr = zBon.zbonNummer,
                locName = stammdaten.name,
                locStrasse = stammdaten.strasse,
                locPlz = stammdaten.plz,
                locOrt = stammdaten.ort,
                locLand = toIsoAlpha3Country(stammdaten.land),
                locUstId = stammdaten.ustId, // never the Steuernummer (audit STAM-8)
            )
        }

    /**
     * Generates stamm_kassen.csv row DTOs from shop info.
     *
     * Per DSFinV-K spec 3.2.3: Cash register/POS information.
     */
    internal fun generateStammKassen(
        zBons: List<ZBonRecord>,
        shopInfo: ShopInfoRecord,
        cashRegisterId: String,
        kassenConfig: ShopConfigurationDto.KassenMeldungConfigDto = ShopConfigurationDto.KassenMeldungConfigDto(),
        keineUstZuordnungZNrs: Set<Long> = emptySet(),
    ): List<DsfinvkExportDto.StammKassenRowDto> =
        zBons.map { zBon ->
            // Round-7 C3: per-closing snapshot when this closing has one, else the live config —
            // the same shape as [stammdatenFor] one file over. Resolution (the ifBlank defaults)
            // lives in KassenStammdatenSnapshot so the snapshot and the fallback cannot emit
            // different bytes for the same data.
            val kasse = KassenStammdatenSnapshot.resolveFor(zBon, kassenConfig)
            DsfinvkExportDto.StammKassenRowDto(
                zKasseId = cashRegisterId,
                zErstellung = formatDateTime(zBon.createdAt),
                zNr = zBon.zbonNummer,
                kasseBrand = kasse.brand,
                kasseModell = kasse.modell,
                // NOT snapshotted, on purpose: Z_KASSE_ID above is derived from this very value,
                // and it is the join key every DSFinV-K file carries. Freezing it per closing
                // while Z_KASSE_ID stayed live would desynchronise the two and break the joins.
                kasseSerienNr = kassenConfig.kasseSeriennr.ifBlank { "SN-${shopInfo.shopId}" },
                kasseSwBrand = kasse.swBrand,
                kasseSwVersion = kasse.swVersion,
                kasseBasiswaehCode = "EUR",
                // "1" exactly when key 7 (UmsatzsteuerNichtErmittelbar) appears in THIS
                // closing's own rows — Tz. 3.2.6: „Wird die ID 7 eingesetzt, ist dies im
                // Kassenabschluss im Datenfeld KEINE_UST_ZUORDNUNG zu dokumentieren" (STAM-7);
                // evaluated per zNr, not blanket across the export range (round-3 STAM-3).
                keineUstZuordnung = if (zBon.zbonNummer in keineUstZuordnungZNrs) "1" else null,
            )
        }

    /**
     * Generates stamm_ust.csv row DTOs for VAT rate definitions.
     *
     * Per DSFinV-K spec 3.2.6: VAT rate definitions.
     */
    internal fun generateStammUst(
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        /**
         * m12: the USt keys each closing's own rows actually reference, keyed by `Z_NR`.
         *
         * §3.2.6: „Die Zuordnung der **verwendeten** Umsatzsteuerschlüssel wird innerhalb der
         * DSFinV-K in den Stammdaten festgelegt." — the keys in USE, not the whole Anlage-2
         * catalogue. Declaring all 15 for every closing padded the file with untrue lines: key 3
         * carries TODAY's §24 rate, which is wrong for a historical closing that never used it, and
         * key 7 carries a KEINE_UST_ZUORDNUNG documentation obligation the moment it is *used*.
         *
         * An empty map keeps the full catalogue, so callers that do not compute usage are unchanged.
         */
        usedKeysByZNr: Map<Long, Set<Int>> = emptyMap(),
    ): List<DsfinvkExportDto.StammUstRowDto> {
        val result = mutableListOf<DsfinvkExportDto.StammUstRowDto>()

        // Umsatzsteuerschlüssel per Anlage 2 (Stand 05.12.2024, audit STAM-6/7).
        // IDs 1-4 carry NO fixed rate in Anlage 2 ("zum Zeitpunkt der Erfassung geltender
        // Satz") — declared here with the CURRENT statutory value; the historical IDs
        // 11/13/21/22/23/33/43 are immutable per the Anlage table. The old key-3=8.40
        // misread the table: 8.40 % is the HISTORICAL ID 43 (historisch ab 01.01.2025).
        val vatRates =
            listOf(
                Triple(1, "19.00", "Allgemeiner Steuersatz (§ 12 Abs. 1 UStG)"),
                Triple(2, "7.00", "Ermäßigter Steuersatz (§ 12 Abs. 2 UStG)"),
                Triple(3, "7.80", "Durchschnittssatz (§ 24 Abs. 1 Nr. 3 UStG)"),
                Triple(4, "5.50", "Durchschnittssatz (§ 24 Abs. 1 Nr. 1 UStG)"),
                Triple(5, "0.00", "Nicht steuerbar"),
                Triple(6, "0.00", "Umsatzsteuerfrei"),
                Triple(7, "0.00", "UmsatzsteuerNichtErmittelbar"),
                Triple(11, "19.00", "Historischer allgemeiner Steuersatz (§ 12 Abs. 1 UStG)"),
                Triple(12, "7.00", "Historischer ermäßigter Steuersatz (§ 12 Abs. 2 UStG)"),
                Triple(13, "10.70", "Historischer Durchschnittssatz (§ 24 Abs. 1 Nr. 3 UStG)"),
                Triple(21, "16.00", "Historischer allgemeiner Steuersatz (§ 12 Abs. 1 UStG)"),
                Triple(22, "5.00", "Historischer ermäßigter Steuersatz (§ 12 Abs. 2 UStG)"),
                Triple(23, "9.50", "Historischer Durchschnittssatz (§ 24 Abs. 1 Nr. 3 UStG)"),
                Triple(33, "9.00", "Historischer Durchschnittssatz (§ 24 Abs. 1 Nr. 3 UStG)"),
                Triple(43, "8.40", "Historischer Durchschnittssatz (§ 24 Abs. 1 Nr. 3 UStG)"),
            )

        zBons.forEach { zBon ->
            // Declaring a SUPERSET is what breaks §3.2.6; declaring a SUBSET would dangle every
            // join from lines_vat/transactions_vat/businesscases/itemamounts, so the filter is
            // driven by what those producers actually emitted for THIS closing.
            val used = usedKeysByZNr[zBon.zbonNummer]
            vatRates
                .filter { (key, _, _) -> used == null || key in used }
                .forEach { (key, rate, description) ->
                    result.add(
                        DsfinvkExportDto.StammUstRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = formatDateTime(zBon.createdAt),
                            zNr = zBon.zbonNummer,
                            ustSchluessel = key,
                            ustSatz = rate,
                            ustBeschr = description,
                        ),
                    )
                }
        }

        return result
    }

    /**
     * Device identity for TSE_ID grouping (STAM-1): the canonical hex serial (the TR-03153 §7.5
     * form the export mandates, and the only form §9.3.2 allows for assigning a TSE) from the
     * `tse_serial_hex` column, falling back to normalizing the raw one on pre-V82 rows; "" when
     * unset. Two transactions share a device iff this key matches — the DB's
     * uniqueIndex(tseSerialHex, transactionNumber) confirms transaction numbers restart per
     * device, so the serial is the only reliable identity.
     */
    internal fun tseSerialKey(tx: TseTransactionRecord): String = tx.serialHex() ?: ""

    /**
     * Round-3 STAM-1: one TSE_ID per physical device that signed the exported Vorgänge.
     * Keyed by the hex-normalized serial; ids assigned 1..N in order of first use (min
     * transaction id) so re-exports are deterministic. Replaces the single hardcoded id 1.
     */
    internal fun buildTseIdBySerial(transactions: List<TseTransactionRecord>): Map<String, Int> =
        transactions
            .asSequence()
            .filter { it.tseMode == TseMode.NORMAL }
            .groupBy { tseSerialKey(it) }
            .filterKeys { it.isNotBlank() }
            .toList()
            .sortedBy { (_, txs) -> txs.minOf { it.id } }
            .mapIndexed { idx, (serial, _) -> serial to idx + 1 }
            .toMap()

    /**
     * Resolves a Vorgang's TSE_ID from its OWN NORMAL transaction's device serial (STAM-1) —
     * never the hardcoded 1. `null` when the Vorgang had no genuine (NORMAL) signature or its
     * device is not among the exported devices.
     */
    internal fun tseIdFor(
        real: TseTransactionRecord?,
        tseIdBySerial: Map<String, Int>,
    ): Int? = real?.let { tseIdBySerial[tseSerialKey(it)] }

    /**
     * The TSE_IDs each closing's own Vorgänge were signed by, read from the transactions_tse rows —
     * the same rows an auditor joins tse.csv against, so the two files cannot disagree (RU-1).
     */
    internal fun usedTseIdsByZNr(transactionsTse: List<DsfinvkExportDto.TseTransaktionenRowDto>): Map<Long, Set<Int>> =
        transactionsTse
            .mapNotNull { row -> row.tseId?.let { row.zNr to it } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, ids) -> ids.toSet() }

    /**
     * Generates stamm_tse.csv row DTOs for TSE master data.
     *
     * Per DSFinV-K spec 3.2.7: TSE device information.
     *
     * Round-3 STAM-1: one row-set per physical device that actually SIGNED the exported closings
     * — TSE_ID resolved per device from [tseIdBySerial], master data from THAT device's latest
     * NORMAL transaction. A single hardcoded id 1 broke on a TSE swap (old-device rows claiming
     * the new device's master data, TSE_TANR colliding across devices). SIMULATION rows carry
     * fabricated values and must never become master data (STAM-5). No genuine device used →
     * tse.csv stays header-only. There is deliberately NO global fallback to a device that signed
     * nothing here: such a device is not a „genutzte" TSE for these closings (audit H8).
     *
     * RU-1: that rule holds per CLOSING, not per export. tse.csv is keyed by Z_NR, so a device is
     * listed only under the closings in [tseIdsByZNr] whose own Vorgänge it signed. Crossing every
     * exported device with every closing made an export spanning a TSE swap claim the new device
     * for closings taken before it was commissioned, and the old one for closings after.
     */
    internal fun generateStammTse(
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        tseIdBySerial: Map<String, Int>,
        exportedTseTransactions: List<TseTransactionRecord>,
        tseIdsByZNr: Map<Long, Set<Int>>,
    ): List<DsfinvkExportDto.StammTseRowDto> {
        val normalBySerial =
            exportedTseTransactions
                .asSequence()
                .filter { it.tseMode == TseMode.NORMAL }
                .groupBy { tseSerialKey(it) }

        // Emit devices in TSE_ID order so re-exports are byte-stable.
        return tseIdBySerial.entries.sortedBy { it.value }.flatMap { (serial, tseId) ->
            // The device's master data comes from its latest NORMAL transaction in this export that
            // actually CARRIES master data. A device known only through SUPERSEDED rows — one that
            // was replaced mid-Vorgang — has rows with no certificate, no public key and no
            // algorithm, because the finish that would have delivered them never landed; picking
            // the newest row outright then emitted a tse.csv entry with every field blank.
            val forSerial = normalBySerial[serial].orEmpty()
            val latest =
                forSerial.filter { !it.certificate.isNullOrBlank() }.maxByOrNull { it.id }
                    ?: forSerial.maxByOrNull { it.id }
                    ?: return@flatMap emptyList()

            // DSFinV-K Anhang E p. 78-79: TSE_ZERTIFIKAT_I holds „die ersten 1.000" base64 chars,
            // TSE_ZERTIFIKAT_II „Rest des Zertifikats" — and, per the Hinweis, „Werden weitere
            // Zertifikatsfelder benötigt (Zertifikat > 2.000 Zeichen), können diese als Felder
            // TSE_ZERTIFIKAT_III, TSE_ZERTIFIKAT_IV, TSE_ZERTIFIKAT_V usw. angelegt werden. Eine
            // Ergänzung in der Beschreibungs-Datei index.xml ist dann zusätzlich vorzunehmen."
            // So we split the WHOLE certificate into 1000-char base64 chunks across as many fields
            // as it needs (real production certs run to 4316 chars = five fields) and never
            // truncate. index.xml declares exactly these fields via the shared StammTseCertificate
            // helper, so tse.csv and the descriptor always agree (audit R2).
            val certificateParts = StammTseCertificate.chunk(latest.certificate)

            // M5 guard: DSFinV-K/TR-03153 §7.5 defines TSE_SERIAL as the hash of the TSE's public
            // key. We do not know the exact byte encoding the vendor firmware hashes (raw EC point?
            // DER SubjectPublicKeyInfo? the full certificate?), so this is a best-effort SHA-256 of
            // the decoded publicKey bytes — a check, not a replacement. A mismatch is logged so an
            // operator can investigate; the stored, vendor-provided serial is still what gets
            // exported (never silently swapped for a guessed value). Compare against the
            // hex-NORMALIZED serial (H7) — the same value emitted as TSE_SERIAL below.
            val derivedSerialHash = deriveTseSerialHashHex(latest.publicKey)
            if (derivedSerialHash != null &&
                !derivedSerialHash.equals(serial.trim(), ignoreCase = true)
            ) {
                logger.warn(
                    "TSE_SERIAL verification: serial='{}' does not match SHA-256(publicKey)='{}'. " +
                        "This may be expected (unverified encoding assumption per TR-03153 §7.5) or may indicate " +
                        "a data integrity issue — exporting the stored value unchanged.",
                    // The same value the comparison used (and the one exported): logging the raw
                    // column instead would print Base64 next to a hex hash on a pre-V82 row and
                    // read as a far worse mismatch than it is.
                    serial,
                    derivedSerialHash,
                )
            }

            zBons.filter { tseId in tseIdsByZNr[it.zbonNummer].orEmpty() }.map { zBon ->
                DsfinvkExportDto.StammTseRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    tseId = tseId,
                    tseSerial = serial,
                    // Never fabricate an algorithm the device didn't declare (STAM-13): a blank
                    // stored value exports blank and is logged — a guessed enum literal would
                    // misdirect signature verification after a device swap.
                    tseSigAlgo =
                        latest.signatureAlgorithm?.takeIf { it.isNotBlank() }
                            ?: "".also { logger.warn("Stamm_TSE: no signatureAlgorithm stored for TSE transaction {}", latest.id) },
                    // m3: the device's real internal log-time format, persisted per transaction
                    // (V102). Falls back to "unixTime" for pre-V102 rows — the correct value for
                    // the Swissbit device those historical rows were signed by.
                    tseZeitformat = latest.logTimeFormat?.takeIf { it.isNotBlank() } ?: "unixTime",
                    tsePdEncoding = "UTF-8",
                    tsePublicKey = latest.publicKey,
                    tseZertifikatParts = certificateParts,
                )
            }
        }
    }

    /**
     * Generates stamm_terminals.csv row DTOs.
     *
     * Per DSFinV-K spec: Terminal information for multi-client POS systems.
     *
     * Round-7 C3: the terminals are resolved PER CLOSING through [KassenStammdatenSnapshot] — the
     * set captured when the closing was taken, else the live `terminals` table for a closing that
     * predates the snapshot. Reading the live table for every Z_NR made a re-export claim
     * terminals that did not exist yet and carry master data edited long afterwards.
     *
     * TERMINAL_SERIENNR here is the snapshotted hardware serial; [DsfinvkTerminalAttribution]
     * replaces it with the terminal code for every terminal the closing's own Vorgänge prove signed
     * as that TSE client (Anhang E p. 85, BKOPF-7/STAM-10).
     */
    internal fun generateStammTerminals(
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        /** The Stamm_Terminals sources, for a closing's snapshot terminals and the live terminal fallback. */
        kassenSources: KassenStammdatenSnapshot.Sources,
    ): List<DsfinvkExportDto.StammTerminalsRowDto> =
        zBons.flatMap { zBon ->
            KassenStammdatenSnapshot.terminalsFor(zBon, kassenSources).map { terminal ->
                DsfinvkExportDto.StammTerminalsRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    terminalId = terminal.terminalId,
                    terminalBrand = terminal.brand,
                    terminalModel = terminal.modell,
                    terminalSerialNr = terminal.seriennr,
                    terminalSwBrand = terminal.swBrand,
                    terminalSwVersion = terminal.swVersion,
                )
            }
        }

    /**
     * m16: the set of valid ISO 3166-1 alpha-3 country codes, taken from the JVM's own locale data.
     *
     * The fall-through used to accept „any three letters", so a typo like „XYZ" was stamped verbatim
     * onto LAND / LOC_LAND for every Kassenabschluss — indistinguishable in the export from a real
     * code, and (unlike the 6-letter „Narnia") never rejected. Validating against the real set keeps
     * a genuine-but-uncommon code like „JPN" working while catching the typo, and needs no
     * hand-maintained table.
     */
    private val iso3CountryCodes: Set<String> by lazy {
        java.util.Locale
            .getISOCountries()
            .map {
                java.util
                    .Locale("", it)
                    .isO3Country
                    .uppercase()
            }.toSet()
    }

    /**
     * Maps country name/code to ISO 3166 ALPHA-3 as required by DSFinV-K.
     */
    private fun toIsoAlpha3Country(country: String?): String {
        if (country.isNullOrBlank()) return "DEU"
        return when (country.lowercase().trim()) {
            "germany", "deutschland", "de", "deu" -> "DEU"
            "austria", "österreich", "oesterreich", "at", "aut" -> "AUT"
            "switzerland", "schweiz", "ch", "che" -> "CHE"
            "france", "frankreich", "fr", "fra" -> "FRA"
            "italy", "italien", "it", "ita" -> "ITA"
            "netherlands", "niederlande", "nl", "nld" -> "NLD"
            "belgium", "belgien", "be", "bel" -> "BEL"
            "luxembourg", "luxemburg", "lu", "lux" -> "LUX"
            "poland", "polen", "pl", "pol" -> "POL"
            "czech republic", "tschechien", "cz", "cze" -> "CZE"
            "denmark", "dänemark", "dk", "dnk" -> "DNK"
            else ->
                if (country.length == 3 && country.uppercase() in iso3CountryCodes) {
                    country.uppercase()
                } else {
                    // Round-3 STAM-6: silently exporting DEU would hide bad master data and stamp a
                    // false country on every Kassenabschluss. Fail the export loudly instead.
                    throw fileGenerationFailed(
                        "shop country '$country' is not a recognizable ISO 3166 ALPHA-3 country — " +
                            "fix the shop master data",
                    )
                }
        }
    }
}
