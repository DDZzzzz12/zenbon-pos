package org.example.project.features.tse.data.service

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseExplanationCategory
import org.example.project.core.domain.enums.tse.TseExplanationSource
import org.example.project.features.tse.domain.models.NewTseExplanation
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.repository.TseExplanationRepository
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.utils.formatter.serialHex

/**
 * Writes the SYSTEM `ORPHAN_ABORT` register entry for the TANR a Vorgang leaves open when its Nachsignierung ends
 * without a signature: cancelled by an operator, or FAILED after its last retry (follow-up 6(b)). The TANR was opened on
 * the device for the Vorgang and never finished; without the entry nothing explained it (the gap analyzer counts a
 * STARTED row as covered). Nothing is written when the Vorgang holds no NORMAL-mode STARTED row with a serial and TANR,
 * e.g. when the start itself failed.
 *
 * Runs in the caller's transaction, so the entry commits with the cancel or the FAILED marking.
 */
class TseOpenTanrExplainer(
    private val tseTransactions: TseTransactionRepository,
    private val explanations: TseExplanationRepository,
) {
    /** The Nachsignierung of ([entityType], [referenceId]) was cancelled by an operator at [at] for [reason]. */
    fun explainAbandoned(
        entityType: TseEntityType,
        referenceId: String,
        at: LocalDateTime,
        reason: String,
    ) = explain(entityType, referenceId) { tanr, vorgang ->
        "TSE-Transaktion $tanr wurde für $vorgang gestartet und nicht abgeschlossen: Die Nachsignierung wurde am " +
            "${formatGermanDateTime(at)} von einem Bediener abgebrochen (Begründung: ${reason.trim()}). Der Vorgang bleibt " +
            "ohne TSE-Signatur. $STILL_OPEN"
    }

    /** The Nachsignierung of ([entityType], [referenceId]) ended FAILED at [at] after [attempts] attempts with [errorCode]. */
    fun explainFailed(
        entityType: TseEntityType,
        referenceId: String,
        at: LocalDateTime,
        attempts: Int,
        errorCode: String,
    ) = explain(entityType, referenceId) { tanr, vorgang ->
        "TSE-Transaktion $tanr wurde für $vorgang gestartet und nicht abgeschlossen: Die Nachsignierung ist am " +
            "${formatGermanDateTime(at)} nach $attempts ${if (attempts == 1) "Versuch" else "Versuchen"} fehlgeschlagen " +
            "(Fehler: $errorCode). Ein erneuter Versuch kann die Transaktion noch abschließen oder durch eine neue TANR " +
            "ersetzen. $STILL_OPEN"
    }

    private fun explain(
        entityType: TseEntityType,
        referenceId: String,
        text: (tanr: Long, vorgang: String) -> String,
    ) {
        val open =
            tseTransactions
                .findCurrentByReference(referenceId, entityType.name)
                ?.takeIf { it.state == TseTransactionState.STARTED && it.tseMode == TseMode.NORMAL }
                ?: return
        val serial = open.serialHex() ?: return
        val tanr = open.transactionNumber ?: return
        explanations.insert(
            NewTseExplanation(
                tseSerialHex = serial,
                tanrFrom = tanr,
                tanrTo = tanr,
                category = TseExplanationCategory.ORPHAN_ABORT,
                text = text(tanr, vorgangLabel(entityType, referenceId)).take(MAX_TEXT_LENGTH),
                source = TseExplanationSource.SYSTEM,
                createdByEmployeeId = null,
                supersedesId = null,
            ),
        )
    }

    private fun vorgangLabel(
        entityType: TseEntityType,
        referenceId: String,
    ): String =
        when (entityType) {
            TseEntityType.BILL -> "Kassenbeleg $referenceId"
            TseEntityType.ORDER -> "Bestellung $referenceId"
            TseEntityType.CANCELLATION -> "Positionsstorno $referenceId"
            TseEntityType.KASSENBUCH -> "Kassenbuch-Buchung $referenceId"
            TseEntityType.VOUCHER -> "Gutschein $referenceId"
        }

    private fun formatGermanDateTime(at: LocalDateTime): String {
        fun two(n: Int) = n.toString().padStart(2, '0')
        return "${two(at.day)}.${two(at.month.ordinal + 1)}.${at.year} ${two(at.hour)}:${two(at.minute)}:${two(at.second)}"
    }

    private companion object {
        /** The register column holds 2000 characters. */
        const val MAX_TEXT_LENGTH = 2000

        const val STILL_OPEN =
            "Ist die Transaktion auf dem TSE noch offen, beendet die TSE-Wartung der Kasse sie, sobald sie " +
                "60 Minuten offen ist, als Belegabbruch (AVBelegabbruch)."
    }
}
