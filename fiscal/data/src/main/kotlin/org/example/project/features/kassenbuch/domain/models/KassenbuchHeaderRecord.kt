package org.example.project.features.kassenbuch.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import java.math.BigDecimal
import java.util.UUID

/**
 * One `kassenbuch_header` row: a Kassenbuch entry as stored. Columns as `KassenbuchHeaderTable` declares them;
 * [totalAmount] and [currentBalance] carry the column's scale 4 (`200.0000`), as the entity read them.
 * [belegNr] is text: never order or `MAX` it as text.
 */
data class KassenbuchHeaderRecord(
    val id: Long,
    val shopId: Long,
    val cashBookId: Long,
    val counterpartyBookId: Long?,
    val transferId: String?,
    val employeeId: UUID,
    val entryType: KassenbuchEntryType,
    val belegNr: String,
    val belegDatum: String,
    val belegtext: String,
    val waehrung: String,
    val bu: String?,
    val gegenkonto: String?,
    val kost1: String?,
    val kost2: String?,
    val nachricht: String?,
    val lateBookingReason: String?,
    val totalAmount: BigDecimal,
    val currentBalance: BigDecimal,
    val tseTransactionId: Long?,
    val zBonId: Long?,
    val tseSigningStatus: TseSigningStatus,
    val linkedDocumentId: Long?,
    val correctsHeaderId: Long?,
    val correctionRole: CorrectionRole?,
    val isLocked: Boolean,
    val isZbonAggregate: Boolean,
    val createdAt: LocalDateTime,
)
