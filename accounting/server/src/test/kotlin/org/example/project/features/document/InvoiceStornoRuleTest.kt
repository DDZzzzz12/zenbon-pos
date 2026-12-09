package org.example.project.features.document

import org.example.project.features.document.data.repository.InvoiceStornoRule
import org.example.project.features.document.domain.models.InvoiceStornoKey
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [InvoiceStornoRule] on plain keys: a correction is the `STORNO` row on the same, non-null Beleg whose
 * preceding reference equals the original's number (null-safe) and whose id is higher; the lowest such id wins.
 */
class InvoiceStornoRuleTest {
    private fun key(
        id: Long,
        documentId: Long?,
        source: String = "MANUAL",
        number: String? = null,
        preceding: String? = null,
    ) = InvoiceStornoKey(id, documentId, source, number, preceding)

    private fun storno(
        id: Long,
        documentId: Long?,
        preceding: String?,
    ) = key(id, documentId, source = "STORNO", preceding = preceding)

    @Test
    fun `a correction and its original on one document pair from either side`() {
        val original = key(1, 10, number = "RE-1")
        val correction = storno(2, 10, "RE-1")
        val live = key(3, 10, number = "RE-2")
        val candidates = listOf(original, correction, live)

        assertEquals(correction, InvoiceStornoRule.correctionOf(original, candidates))
        assertEquals(original, InvoiceStornoRule.originalOf(correction, candidates))
        assertEquals(original to correction, InvoiceStornoRule.pairOf(original, candidates))
        assertEquals(original to correction, InvoiceStornoRule.pairOf(correction, candidates))
        assertNull(InvoiceStornoRule.pairOf(live, candidates))
        assertTrue(InvoiceStornoRule.isCorrection(correction))
        assertFalse(InvoiceStornoRule.isCorrection(original))
        assertTrue(InvoiceStornoRule.isFrozen(original, candidates))
        assertTrue(InvoiceStornoRule.isFrozen(correction, candidates))
        assertFalse(InvoiceStornoRule.isFrozen(live, candidates))
        assertEquals(setOf(1L, 2L), InvoiceStornoRule.frozenIdsAmong(candidates, candidates))
        assertEquals(setOf(1L), InvoiceStornoRule.cancelledIdsAmong(candidates, candidates), "originals only")
        assertNull(InvoiceStornoRule.correctionOf(correction, candidates), "a correction is not cancelled by another")
        assertNull(InvoiceStornoRule.originalOf(original, candidates), "an original has no original")
    }

    @Test
    fun `a NULL number pairs with a NULL preceding reference`() {
        val original = key(1, 10, number = null)
        val correction = storno(2, 10, null)
        val numbered = key(3, 10, number = "RE-9")
        val candidates = listOf(original, correction, numbered)

        assertEquals(correction, InvoiceStornoRule.correctionOf(original, candidates))
        assertEquals(original, InvoiceStornoRule.originalOf(correction, candidates))
        assertNull(InvoiceStornoRule.correctionOf(numbered, candidates), "RE-9 is not null")
    }

    @Test
    fun `a supplier's own 381 parsed from XML is not a correction`() {
        val original = key(1, 10, number = "RE-1")
        val supplierCredit = key(2, 10, source = "EINVOICE_XML", number = "GS-1", preceding = "RE-1")
        val candidates = listOf(original, supplierCredit)

        assertFalse(InvoiceStornoRule.isCorrection(supplierCredit))
        assertNull(InvoiceStornoRule.correctionOf(original, candidates))
        assertNull(InvoiceStornoRule.pairOf(supplierCredit, candidates))
        assertEquals(emptySet(), InvoiceStornoRule.frozenIdsAmong(candidates, candidates))
    }

    @Test
    fun `a correction with a lower id than the original pairs with nothing`() {
        val correction = storno(1, 10, "RE-1")
        val original = key(2, 10, number = "RE-1")
        val candidates = listOf(correction, original)

        assertNull(InvoiceStornoRule.correctionOf(original, candidates))
        assertNull(InvoiceStornoRule.originalOf(correction, candidates))
        assertFalse(InvoiceStornoRule.isFrozen(original, candidates))
        assertTrue(InvoiceStornoRule.isFrozen(correction, candidates), "a STORNO row is frozen on its own")
        assertEquals(emptySet(), InvoiceStornoRule.cancelledIdsAmong(candidates, candidates))
    }

    @Test
    fun `two corrections of one original resolve to the lowest id, and two originals to the lowest id`() {
        val original = key(1, 10, number = "RE-1")
        val twin = key(2, 10, number = "RE-1")
        val later = storno(7, 10, "RE-1")
        val earlier = storno(5, 10, "RE-1")
        val candidates = listOf(later, original, earlier, twin)

        assertEquals(earlier, InvoiceStornoRule.correctionOf(original, candidates))
        assertEquals(earlier, InvoiceStornoRule.correctionOf(twin, candidates))
        assertEquals(original, InvoiceStornoRule.originalOf(later, candidates))
        assertEquals(original, InvoiceStornoRule.originalOf(earlier, candidates))
    }

    @Test
    fun `different documents never pair`() {
        val original = key(1, 10, number = "RE-1")
        val elsewhere = storno(2, 11, "RE-1")
        val candidates = listOf(original, elsewhere)

        assertNull(InvoiceStornoRule.correctionOf(original, candidates))
        assertNull(InvoiceStornoRule.originalOf(elsewhere, candidates))
        assertEquals(setOf(2L), InvoiceStornoRule.frozenIdsAmong(candidates, candidates))
    }

    @Test
    fun `a missing document never pairs`() {
        val original = key(1, null, number = "RE-1")
        val correction = storno(2, null, "RE-1")
        val candidates = listOf(original, correction)

        assertNull(InvoiceStornoRule.correctionOf(original, candidates))
        assertNull(InvoiceStornoRule.originalOf(correction, candidates))
        assertNull(InvoiceStornoRule.pairOf(original, candidates))
        assertEquals(emptySet(), InvoiceStornoRule.cancelledIdsAmong(candidates, candidates))
        assertEquals(0, InvoiceStornoRule.liveTwinCount(original, candidates))
    }

    @Test
    fun `liveTwinCount counts the non-corrections on the same document with the same number, itself included`() {
        val original = key(1, 10, number = "RE-1")
        val twin = key(2, 10, number = "RE-1")
        val correction = storno(3, 10, "RE-1")
        val stornoNumbered = key(4, 10, source = "STORNO", number = "RE-1")
        val otherNumber = key(5, 10, number = "RE-2")
        val otherDocument = key(6, 11, number = "RE-1")
        val unnumbered = key(7, 10, number = null)
        val alsoUnnumbered = key(8, 10, number = null)
        val candidates = listOf(original, twin, correction, stornoNumbered, otherNumber, otherDocument, unnumbered, alsoUnnumbered)

        assertEquals(2, InvoiceStornoRule.liveTwinCount(original, candidates))
        assertEquals(1, InvoiceStornoRule.liveTwinCount(otherNumber, candidates))
        assertEquals(2, InvoiceStornoRule.liveTwinCount(unnumbered, candidates), "a null number is equal to a null number")
        assertEquals(0, InvoiceStornoRule.liveTwinCount(original, emptyList()))
    }
}
