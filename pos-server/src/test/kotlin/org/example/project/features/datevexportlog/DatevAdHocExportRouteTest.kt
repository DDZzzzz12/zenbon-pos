package org.example.project.features.datevexportlog

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.example.project.core.domain.dto.datev.CellRef
import org.example.project.core.domain.dto.datev.DatevAccountMappingDto
import org.example.project.core.domain.dto.datev.DatevAccountMappingDto.AccountCell
import org.example.project.core.domain.enums.datev.DatevMappingSide
import org.example.project.core.domain.enums.datev.Kontenrahmen
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.network.ExportWarningHeaders
import org.example.project.core.utils.datev.DatevAccountMappingDefaults
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.accounting.datevKassenbuchEntry
import org.example.project.testutils.seed.accounting.datevSetting
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Contract tests for GET /api/v1/datev/export/ad-hoc: the client derives the
 * saved file's name and MIME type from Content-Disposition/Content-Type, so
 * BUCHUNGSSTAPEL must announce a .csv/text-csv payload and the XML-based types
 * a .zip/application-zip payload.
 */
@Tag("testdb")
@DisplayName("GET /api/v1/datev/export/ad-hoc")
class DatevAdHocExportRouteTest {
    /**
     * Seeds DATEV_XML_CONFIG with the consultant/client numbers the export needs, plus the
     * DATEV_ACCOUNT_MAPPING the Buchungsstapel export refuses to run without.
     *
     * The mapping is taken from [DatevAccountMappingDefaults.seed] rather than hand-written here:
     * [DatevBuchungsstapelMappingGate] only requires *a* configured mapping, and deriving it from
     * the same seed the settings UI pre-fills means new mapping slots cannot rot this fixture into
     * a 409 again. Without it the export answers 409 DATEV_ACCOUNT_MAPPING_REQUIRED — correctly:
     * an unconfigured shop would otherwise get a file that imports cleanly and books the wrong
     * accounts. The KASSENBUCH test needs no mapping (the gate is deliberately not applied to the
     * XML export, which carries the operator's own Gegenkonto through unchanged).
     */
    private fun TestSeed.seedDatevConfig(
        shopId: Long,
        mapping: DatevAccountMappingDto.MappingDto = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR03, nonCashPaymentTypes = emptyList()),
    ) {
        val configJson =
            buildJsonObject {
                put("enabled", true)
                put("kassenName", "Kasse")
                put("exportPath", "")
                put("consultantNumber", "12345")
                put("clientNumber", "67890")
                put("datevExportCadence", "MONTHLY")
            }
        datevSetting(shopId, ConfigKey.DATEV_XML_CONFIG, configJson)
        datevSetting(shopId, ConfigKey.DATEV_ACCOUNT_MAPPING, Json.encodeToJsonElement(mapping).jsonObject)
    }

    @Test
    fun `BUCHUNGSSTAPEL responds with text-csv and a csv filename`() =
        testDbApp(
            setupData = { db ->
                val shop = db.seed.shop()
                db.seed.admin()
                db.seed.seedDatevConfig(shop.shopId)
                db.seed.datevKassenbuchEntry()
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.get(
                    "/api/v1/datev/export/ad-hoc?type=BUCHUNGSSTAPEL&startDate=2026-04-01&endDate=2026-04-30",
                ) { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(ContentType("text", "csv"), response.contentType()?.withoutParameters())

            val contentDisposition = response.headers["Content-Disposition"]
            assertTrue(
                contentDisposition?.contains("datev_buchungsstapel_2026-04-01_2026-04-30.csv") == true,
                "Expected .csv filename in Content-Disposition, got: $contentDisposition",
            )
        }

    @Test
    fun `KASSENBUCH responds with application-zip and a zip filename`() =
        testDbApp(
            setupData = { db ->
                val shop = db.seed.shop()
                db.seed.admin()
                db.seed.seedDatevConfig(shop.shopId)
                db.seed.datevKassenbuchEntry()
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.get(
                    "/api/v1/datev/export/ad-hoc?type=KASSENBUCH&startDate=2026-04-01&endDate=2026-04-30",
                ) { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(ContentType.Application.Zip, response.contentType()?.withoutParameters())

            val contentDisposition = response.headers["Content-Disposition"]
            assertTrue(
                contentDisposition?.contains("datev_xml_kassenbuch_2026-04-01_2026-04-30.zip") == true,
                "Expected .zip filename in Content-Disposition, got: $contentDisposition",
            )
        }

    /**
     * A line whose mapping cell has „Konto automatisch zuordnen" switched off is exported with an
     * empty Gegenkonto, and the download says so in a structured header the client localizes.
     */
    @Test
    fun `BUCHUNGSSTAPEL with a switched-off cell writes an empty Gegenkonto and reports the line`() =
        testDbApp(
            setupData = { db ->
                val shop = db.seed.shop()
                db.seed.admin()
                val seed = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR03, nonCashPaymentTypes = emptyList())
                val standard = seed.income.getValue(KassenbuchLineKind.STANDARD) + ("19" to AccountCell(konto = 8400, autoAssign = false))
                db.seed.seedDatevConfig(shop.shopId, seed.copy(income = seed.income + (KassenbuchLineKind.STANDARD to standard)))
                db.seed.datevKassenbuchEntry()
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.get(
                    "/api/v1/datev/export/ad-hoc?type=BUCHUNGSSTAPEL&startDate=2026-04-01&endDate=2026-04-30",
                ) { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            val summary = ExportWarningHeaders.decodeUnassigned(response.headers[ExportWarningHeaders.UNASSIGNED])
            assertEquals(1, summary?.lineCount, "header: ${response.headers[ExportWarningHeaders.UNASSIGNED]}")
            assertEquals(
                CellRef(side = DatevMappingSide.INCOME, kind = KassenbuchLineKind.STANDARD, rate = "19"),
                summary?.bookings?.single()?.cell,
            )
            val row = response.bodyAsText().split("\r\n")[2].split(";")
            assertEquals("1000", row[6])
            assertEquals("", row[7], "Gegenkonto must be empty, not 8400 and not 0")
        }
}
