package org.example.project.admin.features.kassenbuch

import org.example.project.admin.features.kassenbuch.presentation.SigningTerminalPicker
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SigningTerminalPickerTest {
    private val till = CashBookDto.SigningTerminalCandidateDto(terminalId = 2, name = "Kasse 2", clientId = "c2")

    @Test
    fun aDesignatedTillThatIsNoLongerACandidateIsStaleNotUnset() {
        val picker = SigningTerminalPicker(visible = true, candidates = listOf(till), selectedId = 1, savedId = 1, savedName = "Kasse 1")
        assertTrue(picker.savedIsStale)
        assertTrue(picker.showsStale)
        assertEquals(null, picker.selectedName)
    }

    @Test
    fun anEligibleDesignationIsNotStale() {
        val picker = SigningTerminalPicker(visible = true, candidates = listOf(till), selectedId = 2, savedId = 2, savedName = "Kasse 2")
        assertFalse(picker.savedIsStale)
        assertEquals("Kasse 2", picker.selectedName)
    }

    @Test
    fun pickingAnotherTillStopsShowingTheStaleOne() {
        val picker = SigningTerminalPicker(visible = true, candidates = listOf(till), selectedId = 2, savedId = 1, savedName = "Kasse 1")
        assertTrue(picker.savedIsStale)
        assertFalse(picker.showsStale)
    }
}
