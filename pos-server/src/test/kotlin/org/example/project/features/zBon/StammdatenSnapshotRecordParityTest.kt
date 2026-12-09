package org.example.project.features.zBon

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.zBon.domain.KassenStammdatenSnapshot
import org.example.project.features.zBon.domain.StammdatenSnapshot
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.kassenSources
import org.example.project.testutils.seed.snapshotKassenStammdaten
import org.example.project.testutils.seed.zbon.snapshotStammdaten
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Stammdaten snapshots on records: the record freezes of both snapshots against the snapshot a closing's opening
 * writes ([StammdatenSnapshot.of], [KassenStammdatenSnapshot.kassenFor] and its terminal rows; `snapshotStammdaten`,
 * `snapshotKassenStammdaten`), and the record [KassenStammdatenSnapshot.terminalsFor] against the same rule read
 * straight off the stored rows (`zbon`, `terminals`, `zbon_stamm_terminals` in plain SQL; on H2 it was the Exposed
 * entity graph).
 * Every write runs in its own transaction and every comparison reads the stored rows back as records.
 */
@Tag("testdb")
class StammdatenSnapshotRecordParityTest {
    private lateinit var db: TestDbScope
    private val zBons by lazy { db.seed.repository<ZBonRecordRepository>() }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() = db.close()

    private fun <T> tx(block: () -> T): T = db.seed.write(block)

    @Test
    fun `record and entity snapshots write the same columns`() {
        val full = db.seed.shop(shopName = "Voll GmbH", zipCode = 1067, shopTaxNumber = "143/815/09876", ustIdNr = "DE123456789")
        val bare = db.seed.shop(shopName = "Leer GmbH", zipCode = 80331, shopTaxNumber = null, ustIdNr = null)
        val admin = db.seed.admin().id

        listOf(full, bare).forEachIndexed { i, shop ->
            val byEntity = closing(shop, admin, nummer = 1L + i * 10)
            val byRecord = closing(shop, admin, nummer = 2L + i * 10)
            db.seed.snapshotStammdaten(byEntity, shop.shopId)

            val frozen = tx { StammdatenSnapshot.freezeUnsnapshottedClosings(shopRecord(shop), zBons) }

            assertEquals(1, frozen, "only the closing without a snapshot is frozen")
            val expected = tx { StammdatenSnapshot.of(shopRecord(shop)) }
            assertEquals(stamm(byEntity), stamm(byRecord), "${shop.shopName}: the opening's snapshot and the freeze write the same columns")
            assertEquals(
                listOf(expected.name, expected.strasse, expected.plz, expected.ort, expected.land, expected.stnr, expected.ustId),
                stamm(byRecord),
            )
            if (shop == full) assertEquals("01067", stamm(byRecord)[2], "the PLZ is stored padded")
            if (shop == bare) assertEquals(listOf(null, null), stamm(byRecord).subList(5, 7), "no STNR/USTID snapshots both as null")
        }
    }

    @Test
    fun `freeze touches only unsnapshotted closings`() {
        val shop = db.seed.shop(shopName = "Alt GmbH")
        val other = db.seed.shop(shopName = "Andere GmbH")
        val admin = db.seed.admin().id
        val snapshotted = closing(shop, admin, nummer = 1)
        db.seed.snapshotStammdaten(snapshotted, shop.shopId)
        tx { db.seed.repository<ShopInfoRepository>().update(shop.shopId, ShopInfoDto.UpdateShopInfoRequestDto(shopName = "Neu GmbH")) }
        val pending = closing(shop, admin, nummer = 2)
        val otherShops = closing(other, admin, nummer = 1)
        writeKassenConfig(shop, swVersion = "1.0.0")
        seedTerminal("dev-1", "T001")
        db.seed.snapshotKassenStammdaten(snapshotted, shop.shopId)
        val kassenBefore = tx { zBons.findById(snapshotted)!! to zBons.stammTerminalsOf(snapshotted) }

        assertEquals(1, tx { StammdatenSnapshot.freezeUnsnapshottedClosings(shopRecord(shop), zBons) })
        assertEquals("Alt GmbH", stamm(snapshotted)[0], "a present shop snapshot is never overwritten")
        assertEquals("Neu GmbH", stamm(pending)[0])
        assertNull(stamm(otherShops)[0], "another shop's closing is not frozen")

        seedTerminal("dev-2", "T002")
        assertEquals(1, tx { KassenStammdatenSnapshot.freezeUnsnapshottedClosings("2.0.0", db.seed.kassenSources()) })
        val kassenAfter = tx { zBons.findById(snapshotted)!! to zBons.stammTerminalsOf(snapshotted) }
        assertEquals(kassenBefore, kassenAfter, "a present cash-register snapshot and its terminals are never touched")
        assertEquals(2, tx { zBons.stammTerminalsOf(pending) }.size, "the pending closing froze both live terminals")
        assertNull(tx { zBons.findById(otherShops)!!.stammKasseSnapshotAt }, "a shop without a Kassenmeldung row is skipped")
        assertEquals(0, tx { KassenStammdatenSnapshot.freezeUnsnapshottedClosings("2.0.0", db.seed.kassenSources()) })

        assertEquals(1, tx { KassenStammdatenSnapshot.freezeUnsnapshottedClosingsBeforeTerminalRewrite(db.seed.kassenSources()) })
        assertNotNull(tx { zBons.findById(otherShops)!!.stammKasseSnapshotAt }, "the terminal-side freeze covers every shop")
        assertEquals(0, tx { KassenStammdatenSnapshot.freezeUnsnapshottedClosingsBeforeTerminalRewrite(db.seed.kassenSources()) })
    }

    @Test
    fun `the Kassen snapshot and terminals equal the entity's`() {
        val shop = db.seed.shop(shopName = "Kasse GmbH")
        val second = db.seed.shop(shopName = "Zweit GmbH")
        val admin = db.seed.admin().id
        writeKassenConfig(shop, swVersion = "1.0.0", brand = "Alt Kassen AG")
        seedTerminal("dev-1", "T001")
        seedTerminal("dev-2", "T002", swVersion = null)
        val byEntity = closing(shop, admin, nummer = 1)
        val byRecord = closing(shop, admin, nummer = 2)
        val bySecondShop = closing(second, admin, nummer = 1)
        db.seed.snapshotKassenStammdaten(byEntity, shop.shopId)

        assertEquals(1, tx { KassenStammdatenSnapshot.freezeUnsnapshottedClosings("2.0.0", db.seed.kassenSources()) })
        assertEquals(1, tx { KassenStammdatenSnapshot.freezeUnsnapshottedClosingsBeforeTerminalRewrite(db.seed.kassenSources()) })

        val entity = kassen(byEntity)
        assertEquals(entity, kassen(byRecord), "the version freeze writes the opening's columns")
        assertEquals(listOf("Alt Kassen AG", "Alt Modell 1", "Alt Software GmbH", "1.0.0"), entity)
        val defaults = KassenStammdatenSnapshot.resolveLive(ShopConfigurationDto.KassenMeldungConfigDto())
        assertEquals(listOf(defaults.brand, defaults.modell, defaults.swBrand, defaults.swVersion), kassen(bySecondShop), "no Kassenmeldung row: the defaults")
        assertEquals(terminalRows(byEntity), terminalRows(byRecord))
        assertEquals(terminalRows(byEntity), terminalRows(bySecondShop), "the live terminal set is not filtered by shop")
        assertEquals(2, terminalRows(byEntity).size)

        val unsnapshotted = closing(shop, admin, nummer = 3)
        listOf(byEntity, byRecord, bySecondShop, unsnapshotted).forEach { id ->
            assertEquals(
                storedTerminals(id),
                tx { KassenStammdatenSnapshot.terminalsFor(zBons.findById(id)!!, db.seed.kassenSources()) },
                "closing $id: record terminalsFor and the stored rows agree",
            )
        }
        val at = LocalDateTime(2026, 3, 3, 22, 0)
        val record = tx { KassenStammdatenSnapshot.kassenFor(shop.shopId, db.seed.repository<ConfigurationRepository>(), at) }
        assertEquals(at, record.snapshotAt)
        assertEquals(entity, listOf(record.brand, record.modell, record.swBrand, record.swVersion))
        val rows = tx { KassenStammdatenSnapshot.terminalRows(db.seed.repository<TerminalRepository>()) }
        assertEquals(
            terminalRows(byEntity),
            rows.map {
                listOf(it.terminalId, it.terminalBrand, it.terminalModell, it.terminalSeriennr, it.terminalSwBrand, it.terminalSwVersion)
            },
        )
        assertTrue(rows.any { it.terminalSwVersion == null }, "a terminal without a version keeps its null")
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The Stamm_Terminals rows of closing [id] read straight off the stored rows, as the export read them off the entity
     * graph before it moved to records: the closing's snapshot terminals in id order when it has a snapshot, else every
     * live terminal.
     */
    private fun storedTerminals(id: Long): List<KassenStammdatenSnapshot.ResolvedTerminal> {
        val snapshotAt = db.sql.rows("SELECT stamm_kasse_snapshot_at FROM zbon WHERE zbon_id = ?", id).single()["stamm_kasse_snapshot_at"]
        val rows =
            if (snapshotAt == null) {
                db.sql.rows(
                    "SELECT terminal_id, terminal_brand, terminal_model AS terminal_modell, terminal_serial_nr AS terminal_seriennr, " +
                        "terminal_sw_brand, terminal_sw_version FROM terminals ORDER BY id",
                )
            } else {
                db.sql.rows(
                    "SELECT terminal_id, terminal_brand, terminal_modell, terminal_seriennr, terminal_sw_brand, terminal_sw_version " +
                        "FROM zbon_stamm_terminals WHERE zbon_id = ? ORDER BY id",
                    id,
                )
            }
        return rows.map {
            KassenStammdatenSnapshot.ResolvedTerminal(
                terminalId = it["terminal_id"] as String,
                brand = it["terminal_brand"] as String?,
                modell = it["terminal_modell"] as String?,
                seriennr = it["terminal_seriennr"] as String?,
                swBrand = it["terminal_sw_brand"] as String,
                swVersion = it["terminal_sw_version"] as String?,
            )
        }
    }

    private fun closing(
        shop: ShopInfoRecord,
        admin: java.util.UUID,
        nummer: Long,
    ): Long {
        val at = LocalDateTime(2026, 3, nummer.toInt() % 28 + 1, 8, 0)
        return db.fiscalRows.zBonOver(shop.shopId, admin, start = at, end = LocalDateTime(at.year, at.month, at.day, 22, 0), nummer = nummer)
    }

    private fun shopRecord(shop: ShopInfoRecord) = db.seed.repository<ShopInfoRepository>().findById(shop.shopId)!!

    private fun record(id: Long): ZBonRecord = tx { zBons.findById(id)!! }

    private fun stamm(id: Long): List<String?> =
        record(id).let { listOf(it.stammName, it.stammStrasse, it.stammPlz, it.stammOrt, it.stammLand, it.stammStnr, it.stammUstId) }

    private fun kassen(id: Long): List<String?> =
        record(id).let {
            assertNotNull(it.stammKasseSnapshotAt, "closing $id carries a cash-register snapshot")
            listOf(it.stammKasseBrand, it.stammKasseModell, it.stammKasseSwBrand, it.stammKasseSwVersion)
        }

    private fun terminalRows(id: Long): List<List<String?>> =
        tx { zBons.stammTerminalsOf(id) }.map {
            listOf(it.terminalId, it.terminalBrand, it.terminalModell, it.terminalSeriennr, it.terminalSwBrand, it.terminalSwVersion)
        }

    private fun writeKassenConfig(
        shop: ShopInfoRecord,
        swVersion: String,
        brand: String = "Alt Kassen AG",
    ) = tx {
        db.seed.repository<ConfigurationRepository>().setSetting(
            shopId = shop.shopId,
            configKey = ConfigKey.KASSEN_MELDUNG_CONFIG,
            value =
                """{"kasseSeriennr":"SN-1","kasseBrand":"$brand","kasseModell":"Alt Modell 1",""" +
                    """"kasseSwBrand":"Alt Software GmbH","kasseSwVersion":"$swVersion"}""",
        )
    }

    private fun seedTerminal(
        deviceId: String,
        clientId: String,
        swVersion: String? = "1.0.0",
    ) = db.fiscalRows.terminal(
        clientId = clientId,
        deviceId = deviceId,
        terminalBrand = "Terminal AG",
        terminalModel = "Tablet",
        terminalSerialNr = "SER-$clientId",
        terminalSwBrand = "Client GmbH",
        terminalSwVersion = swVersion,
    )
}
