package org.example.project.features.fiscalgolden

import org.example.project.features.tse.data.service.TseDeviceInfoCache

/**
 * The process-wide [TseDeviceInfoCache] a NORMAL-mode signing writes into. The scenario starts
 * from an empty cache, so its output does not depend on which test class ran before it, and leaves
 * it as it found it: the serial cleared (the reset the signer's tests use), the log-time format
 * put back. `logTimeFormat` has no reset of its own, so it is set through its backing field.
 */
internal class DeviceCacheState(
    private val logTimeFormat: String?,
) {
    fun restore() {
        TseDeviceInfoCache.forgetSerialForTests()
        setLogTimeFormat(logTimeFormat)
    }

    companion object {
        fun takeAndReset(): DeviceCacheState {
            val saved = DeviceCacheState(TseDeviceInfoCache.logTimeFormat)
            TseDeviceInfoCache.forgetSerialForTests()
            setLogTimeFormat(null)
            return saved
        }

        private fun setLogTimeFormat(value: String?) {
            TseDeviceInfoCache::class.java
                .getDeclaredField("logTimeFormat")
                .apply { isAccessible = true }
                .set(null, value)
        }
    }
}
