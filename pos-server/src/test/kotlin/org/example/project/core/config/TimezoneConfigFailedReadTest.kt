package org.example.project.core.config

import kotlinx.datetime.TimeZone
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals

/**
 * A cold-cache shop-timezone read that fails falls back to the system zone for that call only; the next
 * call reads the shop's zone. The read joins a caller's open transaction, so it fails whenever that
 * transaction is unhealthy (on PostgreSQL an aborted one answers 25P02); caching the fallback used to stamp
 * system-zone times until `clearCache()`.
 *
 * On TestDb (step 5 S4j) the failure is a real driver error on the first read: the shop repository's first call runs
 * a statement on a missing table inside the read's transaction (the H2 version poisoned a caller's Exposed flush
 * through `CallerClosingFixture`, a bridge-only shape).
 */
@Tag("testdb")
@DisplayName("A failed shop-timezone read is not cached")
class TimezoneConfigFailedReadTest {
    private lateinit var db: TestDbScope
    private val failNext = AtomicBoolean(false)

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
        val real: ShopInfoRepository = db.seed.repository()
        val engine = db.engine
        val failingOnce =
            object : ShopInfoRepository by real {
                override fun first() =
                    if (failNext.compareAndSet(true, false)) {
                        engine.driver.execute(null, "SELECT missing_column FROM timezone_missing_table", 0)
                        error("unreachable: the statement above fails")
                    } else {
                        real.first()
                    }
            }
        startKoin {
            modules(
                module {
                    single<DatabaseEngine> { engine }
                    single<Transactor> { engine.transactor }
                    single<ShopInfoRepository> { failingOnce }
                },
            )
        }
        db.seed.shop()
        db.seed.rows.update("shop_info", mapOf("shop_timezone" to SHOP_ZONE), mapOf("shop_name" to "Test Shop"))
        TimezoneConfig.clearCache()
    }

    @AfterEach
    fun tearDown() {
        TimezoneConfig.clearCache()
        stopKoin()
        db.close()
    }

    @Test
    fun `a read that fails inside an unhealthy caller falls back once and the next call reads the shop's zone`() {
        failNext.set(true)
        val during = TimezoneConfig.getApplicationTimeZone()

        assertEquals(TimeZone.currentSystemDefault(), during, "the failed read answers the system zone for that call")
        assertEquals(TimeZone.of(SHOP_ZONE), TimezoneConfig.getApplicationTimeZone(), "the next call reads the shop's zone")
    }

    private companion object {
        /** Any zone that is not the build machine's own, so the two answers can be told apart. */
        val SHOP_ZONE = if (TimeZone.currentSystemDefault().id == "Pacific/Kiritimati") "Asia/Tokyo" else "Pacific/Kiritimati"
    }
}
