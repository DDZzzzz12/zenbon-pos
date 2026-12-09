package org.example.project.core.utils

import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The printed Z-Bon names the shop's country in German. The release JRE has no `jdk.localedata`, so the
 * name must not come from `Locale`; running with an English default locale is the closest a test gets.
 */
class GermanCountryNameTest {
    private val original = Locale.getDefault()

    @AfterTest
    fun restore() = Locale.setDefault(original)

    @Test
    fun english_and_iso_spellings_print_in_german() {
        Locale.setDefault(Locale.ENGLISH)

        assertEquals("Deutschland", GermanCountryName.of("DE"))
        assertEquals("Deutschland", GermanCountryName.of("Germany"))
        assertEquals("Österreich", GermanCountryName.of("AT"))
    }

    @Test
    fun unknown_text_is_printed_as_typed() {
        assertEquals("Atlantis", GermanCountryName.of("Atlantis"))
    }
}
