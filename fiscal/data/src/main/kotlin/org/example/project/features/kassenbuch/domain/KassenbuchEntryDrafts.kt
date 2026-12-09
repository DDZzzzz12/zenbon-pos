package org.example.project.features.kassenbuch.domain

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchEntry
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchLine
import java.math.BigDecimal
import java.util.UUID

/**
 * Turns the DTO pair every Kassenbuch caller builds ([KassenbuchDto.KassenbuchData] plus its
 * [KassenbuchDto.LineItemData]) into the [NewKassenbuchEntry] the row writer stores. Pure: no read, no clock.
 *
 * The conversions are the entity writer's: `BigDecimal(vorzBetrag)` (a malformed amount throws
 * [NumberFormatException], as it did there), and `Double.toBigDecimal()` for `kostmenge` and `skonto`. The header-level
 * `vorzBetrag`, `uStSatz`, `gegenkonto`, `kostmenge` and `skonto` of the DTO are not columns of the header and are not
 * carried.
 */
object KassenbuchEntryDrafts {
    fun of(
        shopId: Long,
        employeeId: UUID,
        header: KassenbuchDto.KassenbuchData,
        lines: List<KassenbuchDto.LineItemData>,
        status: TseSigningStatus,
    ): NewKassenbuchEntry =
        NewKassenbuchEntry(
            shopId = shopId,
            cashBookId = header.cashBookId,
            counterpartyBookId = header.counterpartyBookId,
            transferId = header.transferId,
            employeeId = employeeId,
            entryType = header.entryType,
            belegNr = header.belegNr,
            belegDatum = header.belegDatum,
            belegtext = header.belegtext,
            waehrung = header.waehrung,
            bu = header.bu,
            kost1 = header.kost1,
            kost2 = header.kost2,
            nachricht = header.nachricht,
            lateBookingReason = header.lateBookingReason,
            correctsHeaderId = header.correctsHeaderId,
            correctionRole = header.correctionRole,
            isZbonAggregate = header.isZbonAggregate,
            tseSigningStatus = status,
            lines = lines.map(::lineOf),
        )

    private fun lineOf(line: KassenbuchDto.LineItemData): NewKassenbuchLine =
        NewKassenbuchLine(
            vorzBetrag = BigDecimal(line.vorzBetrag),
            ustSatz = line.ustSatz,
            belegtext = line.belegtext,
            kostmenge = line.kostmenge?.toBigDecimal(),
            skonto = line.skonto?.toBigDecimal(),
            kind = line.kind,
            paymentTypeId = line.paymentTypeId,
        )
}
