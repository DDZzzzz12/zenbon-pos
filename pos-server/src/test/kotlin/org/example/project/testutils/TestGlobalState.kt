package org.example.project.testutils

import org.example.project.core.config.TimezoneConfig
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.registerTimeProvider

/**
 * Process-wide state a boot leaves behind that no pool close or Koin stop clears: `initDB` registers
 * [TimezoneConfig] as the global [TimeProvider], and that object caches the shop timezone in a static field. A later
 * class in the same JVM would otherwise stamp times in the previous class's shop zone.
 */
object TestGlobalState {
    fun restoreTimeDefaults() {
        registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
        TimezoneConfig.clearCache()
    }
}
