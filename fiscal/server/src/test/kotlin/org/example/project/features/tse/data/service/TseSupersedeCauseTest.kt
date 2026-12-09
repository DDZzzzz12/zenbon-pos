package org.example.project.features.tse.data.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Follow-up 6(a): each supersede cause writes its own register text; only NOT_OPEN says the answer was lost. */
class TseSupersedeCauseTest {
    @Test
    fun `NOT_OPEN keeps the text the register has always held`() {
        assertEquals(
            "TSE-Transaktion 1003 abgeschlossen, Antwort nicht erhalten; der Vorgang wurde unter neuer TANR signiert (BSI TR-03153-1 §9.4).",
            TseSupersedeCause.NOT_OPEN.explanationText(1003),
        )
    }

    @Test
    fun `no other cause claims the device closed the TANR and the answer was lost`() {
        (TseSupersedeCause.entries - TseSupersedeCause.NOT_OPEN).forEach { cause ->
            val text = cause.explanationText(1007)
            assertFalse("abgeschlossen, Antwort nicht erhalten" in text, "$cause: $text")
            assertTrue(text.startsWith("TSE-Transaktion 1007"), "$cause: $text")
        }
    }

    @Test
    fun `each cause names its own reason`() {
        assertTrue("Neustart" in TseSupersedeCause.DEVICE_UNIDENTIFIED.explanationText(1))
        assertTrue("anderen TSE gestartet" in TseSupersedeCause.OTHER_DEVICE.explanationText(1))
        assertTrue("andere Transaktion" in TseSupersedeCause.FOREIGN_ANSWER.explanationText(1))
        assertTrue("Simulationsmodus" in TseSupersedeCause.SIMULATION.explanationText(1))
        assertFalse("neuer TANR" in TseSupersedeCause.SIMULATION.explanationText(1))
    }

    @Test
    fun `every text is distinct and fits the register column`() {
        val texts = TseSupersedeCause.entries.map { it.explanationText(Long.MAX_VALUE) }
        assertEquals(texts.size, texts.toSet().size)
        texts.forEach { assertTrue(it.length <= 2000, it) }
    }
}
