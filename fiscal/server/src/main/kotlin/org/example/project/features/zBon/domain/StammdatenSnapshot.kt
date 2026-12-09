package org.example.project.features.zBon.domain

import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.zBon.domain.models.ZBonStammdaten
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository

/**
 * The single definition of "the Stammdaten belonging to a Kassenabschluss".
 *
 * DSFinV-K Tz. 3.2 (p.23) binds the shop master data TO a Kassenabschluss — „für jeden
 * Kassenabschluss nur einmal gespeichert". A closing must export the identity that applied when it
 * was taken, not whatever `shop_info` says at export time (audit KABS-2).
 *
 * There are exactly two moments at which that identity can still be recorded truthfully:
 *
 *  1. **at closing time** — `ZBonOpening.open` inserts the new row with [of], and
 *  2. **at edit time** — `FiscalShopIdentityGuard` (inside `ShopInfoServiceImpl.updateShopInfo`) calls
 *     [freezeUnsnapshottedClosings] with the PRE-edit values, for closings taken before (1) existed
 *     (round-6 C5).
 *
 * Both build their values in [of] on purpose. Two copies of the field list would drift, and drift here
 * means a closing snapshotted at creation and a closing frozen at edit time carry different
 * columns — i.e. the export silently changes shape depending on which path recorded the row.
 */
object StammdatenSnapshot {
    /** [shop]'s DSFinV-K Stammdaten in the form a closing stores them. Pure. */
    fun of(shop: ShopInfoRecord): ZBonStammdaten =
        stammdaten(
            name = shop.shopName,
            strasse = shop.shopAddress,
            zipCode = shop.zipCode,
            ort = shop.shopCity,
            land = shop.shopCountry,
            stnr = shop.shopTaxNumber,
            ustId = shop.ustIdNr,
        )

    /**
     * Freeze-on-edit (round-6 C5). Stamps [shop]'s CURRENT — i.e. pre-edit — Stammdaten onto every
     * closing of that shop which still carries no snapshot, and returns how many were frozen.
     *
     * Runs in the caller's transaction, and **must be called BEFORE the update is applied**:
     * those closings were exported (or are exportable) under the OLD identity, so the pre-edit
     * values are the truthful ones. Reading [shop] after the update would stamp the new identity
     * onto historical turnover — precisely the defect KABS-2 set out to fix.
     *
     * Why this exists at all: V95 backfills the same values at migration time, but only behind a
     * precondition requiring a `SHOP_INFO` row in `entry_log`. The setup wizard creates the shop
     * through `ShopInfoRepository.create` directly rather than through `ShopInfoServiceImpl`, so on
     * the standard install path that row is never written and the backfill declines for all
     * history. Freezing here makes history correct going forward whether or not it ever ran.
     *
     * **A non-null snapshot is never touched.** Overwriting one would rewrite fiscal data that may
     * already have been handed to a Prüfer; a closing that has one is already correct by
     * definition, and one taken after this edit is snapshotted at creation instead.
     */
    fun freezeUnsnapshottedClosings(
        shop: ShopInfoRecord,
        zBons: ZBonRecordRepository,
    ): Int {
        val pending = zBons.withoutStammdaten(shop.shopId)
        if (pending.isEmpty()) return 0
        return zBons.fillStammdaten(pending, of(shop))
    }

    /** The one field list both forms share. */
    @Suppress("LongParameterList")
    private fun stammdaten(
        name: String,
        strasse: String,
        zipCode: Int,
        ort: String,
        land: String,
        stnr: String?,
        ustId: String?,
    ) = ZBonStammdaten(
        name = name,
        strasse = strasse,
        // German PLZ are 5 digits and shop_info.zip_code is an INTEGER that drops the leading zero
        // (Dresden 01067 -> 1067). Capture the padded form the export emits, so the snapshot is
        // byte-identical to what the live-row fallback produced for the same closing.
        plz = zipCode.toString().padStart(5, '0'),
        ort = ort,
        // Raw country as stored; the ISO alpha-3 mapping stays at the export seam so both the
        // snapshot and the fallback path go through the same conversion.
        land = land,
        // STNR and USTID are ALTERNATIVES (audit STAM-8) — snapshot each on its own, never copy
        // one into the other.
        stnr = stnr,
        ustId = ustId,
    )
}
