package org.example.project.features.dsfinvk.data.service

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.export.dsfinvk.builder.DsfinvkExportBuilder
import org.example.project.export.dsfinvk.model.TseTarFile
import org.example.project.features.tse.domain.models.TseExportArchiveRecord

/**
 * Everything a DSFinV-K package is built from that the database holds, read in the export's one read transaction: every
 * CSV's rows, the shop name and the requested dates for the ZIP, and the inputs [TseTarAssembly] needs to choose the
 * TARs. The device export, the archive files and the ZIP are produced from it after that transaction has ended.
 */
class DsfinvkPackageRows(
    val transactions: List<DsfinvkExportDto.BonkopfRowDto>,
    val transactionsTse: List<DsfinvkExportDto.TseTransaktionenRowDto>,
    val lineItems: List<DsfinvkExportDto.BonposRowDto>,
    val lineVats: List<DsfinvkExportDto.BonposUstRowDto>,
    val dataPayments: List<DsfinvkExportDto.BonkopfZahlartenRowDto>,
    val businessCases: List<DsfinvkExportDto.ZGvTypRowDto>,
    val paymentSummaries: List<DsfinvkExportDto.ZZahlartRowDto>,
    val cashPerCurrency: List<DsfinvkExportDto.ZWaehrungenRowDto>,
    val allocationGroups: List<DsfinvkExportDto.AllocationGroupRowDto>,
    val references: List<DsfinvkExportDto.ReferenceRowDto>,
    val itemAmounts: List<DsfinvkExportDto.PriceFindingRowDto>,
    val subItems: List<DsfinvkExportDto.SubItemRowDto>,
    val bonkopfUst: List<DsfinvkExportDto.BonkopfUstRowDto>,
    val stammAbschluss: List<DsfinvkExportDto.StammAbschlussRowDto>,
    val stammOrte: List<DsfinvkExportDto.StammOrteRowDto>,
    val stammKassen: List<DsfinvkExportDto.StammKassenRowDto>,
    val stammUst: List<DsfinvkExportDto.StammUstRowDto>,
    val stammTse: List<DsfinvkExportDto.StammTseRowDto>,
    val stammTerminals: List<DsfinvkExportDto.StammTerminalsRowDto>,
    val shopName: String,
    val startDate: String,
    val endDate: String,
    /** The TANRs a device signed for this package, by upper-case hex serial; empty when no TAR was requested. */
    val required: Map<String, Set<Long>>,
    /** When the POS recorded each signed `(serial, TANR)`, for naming an uncovered time range. */
    val recordedAt: Map<Pair<String, Long>, LocalDateTime?>,
    /** The registered archives of exactly the serials in [required], lowest TANR first. */
    val archivesBySerial: Map<String, List<TseExportArchiveRecord>>,
) {
    /** The ZIP of these rows with [tars] (the device TAR first, then the archives); reads no database. */
    fun zip(tars: List<TseTarFile>): ByteArray =
        DsfinvkExportBuilder.buildExportPackage(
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
            shopName = shopName,
            startDate = startDate,
            endDate = endDate,
            tseTarData = tars.firstOrNull()?.bytes,
            tseTarFileName = tars.firstOrNull()?.fileName,
            additionalTseTars = tars.drop(1),
        )
}
