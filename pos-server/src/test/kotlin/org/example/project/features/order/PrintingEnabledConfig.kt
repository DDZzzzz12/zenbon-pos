package org.example.project.features.order

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager

/** The shop's configuration with printing switched on; everything else is the real manager. */
object PrintingEnabledConfig : IShopConfigurationManager by ShopConfigurationManager {
    override suspend fun isPrinterSettingsEnabled(): Boolean = true
}
