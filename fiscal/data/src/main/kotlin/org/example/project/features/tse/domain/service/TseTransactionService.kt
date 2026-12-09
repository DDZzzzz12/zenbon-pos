package org.example.project.features.tse.domain.service

import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.features.tse.domain.models.TseTransactionRecord

/**
 * PROTECTED MODULE — Do not modify without explicit authorization.
 * TSE operations are fiscally regulated (KassenSichV) and changes require careful review.
 *
 * TSE Transaction Service interface for German fiscal compliance.
 *
 * Provides services for creating, managing, and tracking TSE (Technical Security Element)
 * transactions as required by German tax authorities. Handles digital signatures,
 * transaction logging, and compliance verification.
 *
 * Every signing path signs one Vorgang in a single call ([signTransaction]). The start/update/finish,
 * abort, lookup and validation methods had no production caller and were removed (fiscal follow-ups 1
 * and 6(f)); a future multi-step flow goes through `TseSignProvider` and `TseVorgangSigner`, and an
 * abandoned started transaction is closed with `ProcessDataBuilder.buildBelegabbruch()`, which then
 * needs its own DSFinV-K producer.
 *
 * All methods throw `org.example.project.infrastructure.errors.PosException` on failure
 * (B1 amendment); see the cross-walk table in
 * `docs/superpowers/plans/2026-05-04-poserror-tse-migration.md`.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
interface TseTransactionService {
    companion object {
        const val DEFAULT_QUEUE_CLIENT_ID = "POS-QUEUE"

        // DSFinV-K Process Types (Vorgangstypen)
        const val PROCESS_TYPE_RECEIPT = "Kassenbeleg-V1"
        const val PROCESS_TYPE_ORDER = "Bestellung-V1"
        const val PROCESS_TYPE_OTHER = "SonstigerVorgang"

        // Transaction Types for Kassenbeleg-V1 ProcessData
        const val TX_TYPE_RECEIPT = "Beleg"
        const val TX_TYPE_TRANSFER = "AVTransfer"
        const val TX_TYPE_ORDER = "AVBestellung"
        const val TX_TYPE_TRAINING = "AVTraining"
        const val TX_TYPE_VOID = "AVBelegstorno"
        const val TX_TYPE_ABORT = "AVBelegabbruch"
        const val TX_TYPE_BENEFIT = "AVSachbezug"
        const val TX_TYPE_OTHER = "AVSonstige"
        const val TX_TYPE_INVOICE = "AVRechnung"
    }

    /**
     * Signs one Vorgang through `TseVorgangSigner` (pos-server; not linkable from core-data).
     * ([referenceId], [entityType]) must be the same key the signing queue uses for this Vorgang.
     */
    suspend fun signTransaction(
        processType: String = PROCESS_TYPE_RECEIPT,
        processData: String,
        referenceId: String,
        clientId: String,
        entityType: TseEntityType,
    ): TseTransactionRecord?
}
