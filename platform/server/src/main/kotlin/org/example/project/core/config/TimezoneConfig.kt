package org.example.project.core.config

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.db.Transactor
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.registerTimeProvider
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Timezone configuration service for consistent timestamp handling.
 *
 * Provides centralized timezone management by checking ShopInfo table first,
 * then falling back to system timezone. Used for creating consistent timestamps
 * across orders, bills, and other time-sensitive operations.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */

private val logger = LoggerFactory.getLogger(TimezoneConfig::class.java)

/**
 * Service for managing application timezone configuration.
 *
 * Determines the correct timezone to use by checking ShopInfo configuration
 * first, then falling back to system timezone if no shop configuration exists.
 */
object TimezoneConfig : KoinComponent {
    // Resolved from the running Koin on every use, not captured once (see ShopConfigurationManager): a host test that
    // starts a Koin application per test database must not keep the first one's engine.
    private val tx: Transactor get() = get()
    private val shopInfoRepository: ShopInfoRepository get() = get()

    @Volatile
    private var cachedTimeZone: TimeZone? = null

    /**
     * Get the configured timezone for the application.
     *
     * Priority order:
     * 1. ShopInfo.shopTimezone (if exists and valid)
     * 2. System default timezone
     *
     * @return TimeZone to use for application timestamps
     */
    fun getApplicationTimeZone(): TimeZone {
        // Return cached timezone if available
        cachedTimeZone?.let { return it }

        return runBlocking { timeZone() }
    }

    private suspend fun timeZone(): TimeZone {
        // Try to get timezone from the first shop; a missing table (initial startup) or any other failure
        // falls back to the system default for THIS call only and is not cached, so the next call reads
        // again. The read joins a caller's open transaction, and on PostgreSQL an aborted one answers every
        // statement with 25P02: caching that fallback would stamp wrong-zone times until clearCache().
        val shopTimezone =
            try {
                tx.run { shopInfoRepository.first()?.shopTimezone }
            } catch (e: Exception) {
                logger.warn("Shop timezone unavailable, using the system timezone for now: {}", e.message)
                return TimeZone.currentSystemDefault()
            }
        val timeZone =
            if (!shopTimezone.isNullOrBlank()) {
                try {
                    TimeZone.of(shopTimezone)
                } catch (e: Exception) {
                    // If shop timezone is invalid, log and fall back to system
                    println("Invalid shop timezone '$shopTimezone', using system timezone")
                    TimeZone.currentSystemDefault()
                }
            } else {
                // No shop timezone configured, use system default
                TimeZone.currentSystemDefault()
            }

        // Cache the timezone for future use
        cachedTimeZone = timeZone
        return timeZone
    }

    /**
     * Get current timestamp in the application's configured timezone.
     *
     * @return LocalDateTime in the application timezone
     */
    @OptIn(ExperimentalTime::class)
    fun now(): LocalDateTime {
        val timeZone = getApplicationTimeZone()
        return Clock.System.now().toLocalDateTime(timeZone)
    }

    /**
     * Clear the cached timezone (useful when ShopInfo is updated).
     *
     * Call this when shop timezone configuration changes to force
     * re-reading from the database.
     */
    fun clearCache() {
        cachedTimeZone = null
    }

    /**
     * Registers this TimezoneConfig as the application's [TimeProvider].
     *
     * Called once during server startup so that platform/server-common's
     * [currentTimeStamp] and [getTimeZone] use shop-configured timezone.
     */
    fun registerAsTimeProvider() {
        registerTimeProvider(
            object : TimeProvider {
                override fun now(): LocalDateTime = this@TimezoneConfig.now()

                override fun getTimeZone(): TimeZone = getApplicationTimeZone()
            },
        )
    }
}
