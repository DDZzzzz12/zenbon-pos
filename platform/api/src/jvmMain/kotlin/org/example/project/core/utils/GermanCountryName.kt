package org.example.project.core.utils

/**
 * The German display name of a stored free-text country ("Germany", "DE" -> "Deutschland"), for the
 * German-only printed Z-Bon (thermal and PDF). Text that is not a recognised country, or a country outside
 * [NAMES], is returned as typed.
 *
 * A table rather than `Locale.getDisplayCountry(Locale.GERMAN)`: the release JRE is jlinked without
 * `jdk.localedata`, so `java.base` knows only English names and the shipped server would print "Germany"
 * while every test (run on a full JDK) saw "Deutschland".
 */
object GermanCountryName {
    fun of(raw: String): String {
        val iso = CountryCodeNormalizer.toIso2(raw) ?: return raw
        return NAMES[iso] ?: raw
    }

    /** EU, EEA, Switzerland and the common neighbours of a German shop. */
    private val NAMES =
        mapOf(
            "DE" to "Deutschland",
            "AT" to "Österreich",
            "CH" to "Schweiz",
            "LI" to "Liechtenstein",
            "LU" to "Luxemburg",
            "BE" to "Belgien",
            "NL" to "Niederlande",
            "FR" to "Frankreich",
            "IT" to "Italien",
            "ES" to "Spanien",
            "PT" to "Portugal",
            "DK" to "Dänemark",
            "SE" to "Schweden",
            "FI" to "Finnland",
            "NO" to "Norwegen",
            "IS" to "Island",
            "IE" to "Irland",
            "PL" to "Polen",
            "CZ" to "Tschechien",
            "SK" to "Slowakei",
            "HU" to "Ungarn",
            "SI" to "Slowenien",
            "HR" to "Kroatien",
            "RO" to "Rumänien",
            "BG" to "Bulgarien",
            "GR" to "Griechenland",
            "CY" to "Zypern",
            "MT" to "Malta",
            "EE" to "Estland",
            "LV" to "Lettland",
            "LT" to "Litauen",
            "GB" to "Vereinigtes Königreich",
            "TR" to "Türkei",
            "US" to "Vereinigte Staaten",
        )
}
