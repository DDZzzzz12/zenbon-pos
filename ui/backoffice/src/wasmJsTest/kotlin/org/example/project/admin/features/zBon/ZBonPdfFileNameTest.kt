package org.example.project.admin.features.zBon

import org.example.project.admin.features.zBon.presentation.ZBonHubViewModel
import kotlin.test.Test
import kotlin.test.assertEquals

/** The back office names a downloaded Z-Bon PDF by its Z-Nr, never by its surrogate id (fiscal slice 5, lead ruling 1). */
class ZBonPdfFileNameTest {
    @Test
    fun pdfIsNamedByTheZNr() {
        assertEquals("zbon-4.pdf", ZBonHubViewModel.pdfFileName(zbonNummer = 4L))
    }
}
