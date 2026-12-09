package org.example.project.testutils.seed.zbon

import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.zBon.domain.StammdatenSnapshot
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.testutils.seed.TestSeed

/**
 * `testutils.snapshotStammdaten` on [TestSeed] (step 5 S4m): closing [zBonId] gets shop [shopId]'s Stammdaten snapshot
 * as it stands now, as a closing's opening takes it, in one write transaction.
 */
fun TestSeed.snapshotStammdaten(
    zBonId: Long,
    shopId: Long,
) = write {
    val shop = checkNotNull(repository<ShopInfoRepository>().findById(shopId)) { "shop $shopId is missing" }
    repository<ZBonRecordRepository>().fillStammdaten(listOf(zBonId), StammdatenSnapshot.of(shop))
}
