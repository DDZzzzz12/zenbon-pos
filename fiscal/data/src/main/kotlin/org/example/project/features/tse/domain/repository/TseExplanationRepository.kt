package org.example.project.features.tse.domain.repository

import org.example.project.features.tse.domain.models.NewTseExplanation
import org.example.project.features.tse.domain.models.TseExplanationRecord

/**
 * The TSE explanation register (`tse_explanation`). Append-only: there is deliberately no update and no
 * delete (design 2026-09-22 D7). A correction is a new entry naming the one it replaces, which is what
 * keeps the register usable as evidence. Plain data access: every call needs an ambient transaction.
 */
interface TseExplanationRepository {
    /** Stores [new], stamped with the repository's clock, and returns the stored entry. */
    fun insert(new: NewTseExplanation): TseExplanationRecord

    fun byId(id: Long): TseExplanationRecord?

    /** Whether a later entry already names [id] as the one it replaces. */
    fun isSuperseded(id: Long): Boolean

    /**
     * The whole register in the order it was written (by id), superseded entries included. A correction
     * replaces an entry for the findings view, but the earlier text stays part of the record (E2E
     * round 4, R4-5).
     */
    fun all(): List<TseExplanationRecord>
}
