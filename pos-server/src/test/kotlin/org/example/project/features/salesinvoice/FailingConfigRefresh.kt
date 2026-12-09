package org.example.project.features.salesinvoice

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.db.Transactor
import org.koin.core.context.GlobalContext
import java.io.File
import java.sql.SQLException

/**
 * The real configuration manager, with document storage under [root], whose next
 * [getDocumentStoragePath] first goes through a failing configuration refresh.
 *
 * It stands in for `ShopConfigurationManager.getDocumentStoragePath` on a cold or expired cache:
 * `refreshConfiguration` → `loadConfigurationFromDatabase` → `readShopSettings`, whose `tx.run { … }`
 * reads `shop_info` and the settings. Here that read fails with a driver `SQLException` (a lock
 * timeout or a lost connection would), and, as `loadConfigurationFromDatabase`'s `catch` does, the
 * failure is swallowed and the getter answers from what it has. The `tx.run` is the real Koin
 * [Transactor], so inside a caller's coroutine `dbQuery` it joins that transaction exactly as the
 * manager's own does. Nothing in production code is replaced but the storage path.
 */
class FailingConfigRefresh(
    private val root: File,
) : IShopConfigurationManager by ShopConfigurationManager {
    /** Set to fail the next storage-path read's refresh; cleared by that read. */
    @Volatile
    var failNextRefresh = false

    override suspend fun getDocumentStoragePath(): String {
        if (failNextRefresh) {
            failNextRefresh = false
            runCatching {
                GlobalContext.get().get<Transactor>().run<Unit> { throw SQLException("injected: configuration refresh failed") }
            }
        }
        return root.absolutePath
    }
}
