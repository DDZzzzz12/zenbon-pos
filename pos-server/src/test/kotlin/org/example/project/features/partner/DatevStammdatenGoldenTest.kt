package org.example.project.features.partner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.example.project.core.domain.dto.partner.DatevStammdatenExportDto.StammdatenIssueCode
import org.example.project.core.domain.enums.datev.Kontenrahmen
import org.example.project.core.utils.datev.DatevAccountMappingDefaults
import org.example.project.features.partner.domain.service.DatevStammdatenExportService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.Snapshots
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.datevSetting
import org.example.project.testutils.seed.accounting.fx
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The DATEV Debitoren-/Kreditorenstamm file, byte for byte.
 *
 * Recorded once on the Exposed implementation, before the partner/supplier tables moved behind the
 * persistence seam, and never re-recorded during that move: the move must not change one byte DATEV
 * receives. The only value masked is header field 6 ("Erzeugt am"), which is the wall clock; the
 * Wirtschaftsjahr-Beginn is seeded so the header does not drift with the calendar year.
 *
 * The parties are chosen to reach every rule of the resolver that changes the file: both roles on
 * one party (field 232 both ways), a role without a number (skipped), a postcode with a letter
 * (dropped, warning), a merged-away party (excluded), a name past DATEV's field length (truncated),
 * an umlaut (ISO-8859-1), and two IBANs on one party (the first registered one is written).
 *
 * The service goes through Koin and the seed through plain row writes (`AccountingTables`, step 5 S4i: TestDb), never
 * through the repositories whose signatures the move changes. The snapshot was not re-recorded for TestDb.
 */
@Tag("testdb")
@DisplayName("DATEV Stammdaten export — golden bytes")
class DatevStammdatenGoldenTest {
    private companion object {
        const val SNAPSHOT = "datev-stammdaten.snapshot.txt"
        const val LONG_NAME = "Großküchenbedarf und Gastronomieausstattung Handelsges. Nord"
    }

    @Test
    fun `the Stammdaten file is byte-identical to the recorded snapshot`() {
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            seedDatevConfig(db)
            val ids = seedParties(db)

            val result = GlobalContext.get().get<DatevStammdatenExportService>().exportTransient()

            assertEquals(5, result.accountCount)
            assertEquals(
                setOf(StammdatenIssueCode.MISSING_ACCOUNT_NUMBER to ids.unnumbered),
                result.skipped.map { it.code to it.partnerId }.toSet(),
                "exactly the unnumbered creditor is skipped",
            )
            assertEquals(
                setOf(StammdatenIssueCode.NON_NUMERIC_POSTCODE to ids.dutch),
                result.warnings.map { it.code to it.partnerId }.toSet(),
                "exactly the Dutch postcode is dropped with a warning",
            )

            assertTrue(result.bytes.contains(0xFC.toByte()), "ü must be encoded as ISO-8859-1 0xFC")
            val text = String(result.bytes, Charsets.ISO_8859_1)
            assertTrue(text.endsWith("\r\n"), "the file ends with CRLF")
            assertTrue(Regex("(?<!\r)\n").find(text) == null, "every line ends with CRLF, never a bare LF")

            val lines = text.split("\r\n").dropLast(1)
            val header = lines.first().split(";").toMutableList()
            header[5] = "<now>"
            Snapshots.assertMatches(SNAPSHOT, listOf(header.joinToString(";")) + lines.drop(1))
        }
    }

    /** The ids the issue lists name. */
    private data class SeededIds(
        val unnumbered: Long,
        val dutch: Long,
    )

    private fun seedParties(db: TestDbScope): SeededIds =
        db.seed.write {
            val fx = db.fx
            val shopId = fx.firstShopId()

            fun party(
                name: String,
                vatId: String? = null,
                taxNumber: String? = null,
                street: String? = null,
                zip: String? = null,
                city: String? = null,
                country: String? = null,
                mergedInto: Long? = null,
            ): Long =
                fx.partners
                    .insert {
                        this.shopId = shopId
                        this.name = name
                        normalizedName = name.lowercase()
                        this.vatId = vatId
                        this.taxNumber = taxNumber
                        this.street = street
                        this.zip = zip
                        this.city = city
                        this.country = country
                        mergedIntoPartnerId = mergedInto
                    }.id

            fun creditor(
                partnerId: Long,
                creditorNo: String?,
            ) {
                fx.suppliers.insert {
                    this.partnerId = partnerId
                    this.creditorNo = creditorNo
                }
            }

            fun debtor(
                partnerId: Long,
                debtorNo: String,
            ) {
                fx.debtors.insert {
                    this.shopId = shopId
                    this.partnerId = partnerId
                    this.debtorNo = debtorNo
                }
            }

            fun iban(
                partnerId: Long,
                iban: String,
                bic: String?,
            ) {
                fx.insertRow("supplier_bank_account", "partner_id" to partnerId, "iban" to iban, "bic" to bic)
            }

            val mueller =
                party(
                    name = "Müller & Söhne GmbH",
                    vatId = "DE123456789",
                    taxNumber = "1234567890",
                    street = "Friedrichstraße 12",
                    zip = "10115",
                    city = "Berlin",
                    country = "DE",
                )
            creditor(mueller, "70001")
            iban(mueller, "DE02120300000000202051", "BYLADEM1001")
            iban(mueller, "DE89370400440532013000", null)

            val metro = party(name = "Metro AG", vatId = "DE987654321", city = "Düsseldorf", country = "DE")
            creditor(metro, "70002")
            debtor(metro, "10002")

            val unnumbered = party(name = "Ohne Nummer KG", city = "Hamburg", country = "DE")
            creditor(unnumbered, null)

            val dutch = party(name = "Van Dijk BV", vatId = "NL123456789B01", zip = "1234 AB", city = "Amsterdam", country = "NL")
            debtor(dutch, "10004")

            val duplicate = party(name = "Duplikat GmbH", mergedInto = mueller)
            creditor(duplicate, "70005")

            assertEquals(60, LONG_NAME.length, "the long name must exceed DATEV's 50-character name field")
            val long = party(name = LONG_NAME, city = "Bremen", country = "DE")
            creditor(long, "70006")

            SeededIds(unnumbered = unnumbered, dutch = dutch)
        }

    /**
     * Berater-/Mandantennummer, a fixed Wirtschaftsjahr-Beginn and the SKR03 mapping — copied from
     * `DatevStammdatenExportTest.seedDatevConfig()`, plus the fixed year start.
     */
    private fun seedDatevConfig(db: TestDbScope) {
        val shopId = db.fx.firstShopId()
        db.seed.datevSetting(
            shopId,
            ConfigKey.DATEV_XML_CONFIG,
            buildJsonObject {
                put("enabled", true)
                put("consultantNumber", "12345")
                put("clientNumber", "67890")
                put("wirtschaftsjahrBeginn", "2026-01-01")
            },
        )
        val mapping = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR03, nonCashPaymentTypes = emptyList())
        db.seed.datevSetting(shopId, ConfigKey.DATEV_ACCOUNT_MAPPING, Json.encodeToJsonElement(mapping).jsonObject)
    }
}
