package org.example.project.features.kassenbuch.domain.models

import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import java.util.UUID

/**
 * A Kassenbuch entry to write: its header fields and its [lines], in the order they are numbered (from 0).
 *
 * [cashBookId] = null is the shop's fiscal book (the Ladenkasse). [belegDatum] is `DD.MM.YYYY`. A
 * [counterpartyBookId] or [correctsHeaderId] naming no row is stored NULL, as the entity writer stored it. The total,
 * the balance and each line's running sub-balance are computed by the writer from the lines and the book's last
 * balance; `created_at` is the writer's clock.
 */
data class NewKassenbuchEntry(
    val shopId: Long,
    val cashBookId: Long?,
    val counterpartyBookId: Long?,
    val transferId: String?,
    val employeeId: UUID,
    val entryType: KassenbuchEntryType,
    val belegNr: String,
    val belegDatum: String,
    val belegtext: String,
    val waehrung: String,
    val bu: String?,
    val kost1: String?,
    val kost2: String?,
    val nachricht: String?,
    val lateBookingReason: String?,
    val correctsHeaderId: Long?,
    val correctionRole: CorrectionRole?,
    val isZbonAggregate: Boolean,
    val tseSigningStatus: TseSigningStatus,
    val lines: List<NewKassenbuchLine>,
)
