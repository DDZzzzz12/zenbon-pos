package org.example.project.core.websocket

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.features.order.data.service.RotationAssignmentServiceImpl
import org.example.project.features.order.data.service.RotationNextNotifier
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.joinRotationPool
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** The notifier is a process-wide object, so every assertion is relative to a baseline snapshot. */
@Tag("testdb")
class RotationNextNotifierTest {
    @AfterEach
    fun tearDown() = NotificationHub.resetForTest()

    private fun TestDbScope.install() =
        RotationNextNotifier.install(
            RotationAssignmentServiceImpl(
                employeeRepository = seed.repository(),
                configManager = ShopConfigurationManager,
                permissionGroups = seed.repository(),
                employeeInfoRepository = seed.repository(),
                cursor = seed.repository(),
                tx = engine.transactor,
            ),
        )

    private fun TestDbScope.seedPoolEmployee(number: String) {
        val emp = seed.cashier(employeeNumber = number, username = "u_$number")
        seed.joinRotationPool(emp.id)
    }

    private suspend fun observe(): Channel<OutgoingFrame> {
        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
        NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
        return out
    }

    private fun Channel<OutgoingFrame>.drain(): List<NotificationDto.RotationNextUpdateDto> {
        val updates = mutableListOf<NotificationDto.RotationNextUpdateDto>()
        while (true) {
            val frame = tryReceive().getOrNull() ?: break
            val msg = (frame as? OutgoingFrame.Event)?.event?.message
            if (msg is NotificationDto.RotationNextUpdateDto) updates += msg
        }
        return updates
    }

    @Test
    fun publishBroadcastsCurrentNextWithIncreasingVersion() =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seedPoolEmployee("001")
                db.seed.setRoundRobinAssignment(true)
                db.install()
                runBlocking {
                    val out = observe()
                    val base = RotationNextNotifier.snapshot().version
                    RotationNextNotifier.publishCurrent()
                    RotationNextNotifier.publishCurrent()
                    val got = out.drain()
                    assertEquals(2, got.size)
                    assertEquals(base + 1, got[0].version)
                    assertEquals(base + 2, got[1].version)
                    assertEquals("001", got[0].next?.employeeNumber)
                }
            },
        ) { _, _ -> }

    @Test
    fun publishWithToggleOffBroadcastsNullNext() =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seedPoolEmployee("001")
                db.seed.setRoundRobinAssignment(false)
                db.install()
                runBlocking {
                    val out = observe()
                    RotationNextNotifier.publishCurrent()
                    val got = out.drain()
                    assertEquals(1, got.size)
                    assertNull(got[0].next)
                }
            },
        ) { _, _ -> }

    @Test
    fun concurrentPublishesBroadcastInVersionOrder() =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seedPoolEmployee("001")
                db.seed.setRoundRobinAssignment(true)
                db.install()
                runBlocking {
                    val out = observe()
                    coroutineScope {
                        (1..20).map { async { RotationNextNotifier.publishCurrent() } }.awaitAll()
                    }
                    val versions = out.drain().map { it.version }
                    assertEquals(20, versions.size)
                    assertEquals(versions.sorted(), versions)
                    assertEquals(20, versions.toSet().size)
                }
            },
        ) { _, _ -> }

    @Test
    fun versionIsSeededFromTheClockSoItSurvivesARestart() =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.install()
                runBlocking {
                    // A counter starting at 0 would make every post-restart event look older than what a
                    // client already holds. Seeded from boot time, it is past any 2020 epoch millisecond.
                    val version = RotationNextNotifier.snapshot().version
                    assertTrue(version > EPOCH_2020_MILLIS, "version $version was not seeded from the clock")
                }
            },
        ) { _, _ -> }

    @Test
    fun snapshotDoesNotBumpVersion() =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seedPoolEmployee("001")
                db.seed.setRoundRobinAssignment(true)
                db.install()
                runBlocking {
                    val a = RotationNextNotifier.snapshot()
                    val b = RotationNextNotifier.snapshot()
                    assertEquals(a.version, b.version)
                    assertNotNull(a.next)
                }
            },
        ) { _, _ -> }

    @Test
    fun snapshotAndPublishAgree() =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seedPoolEmployee("001")
                db.seedPoolEmployee("002")
                db.seed.setRoundRobinAssignment(true)
                db.install()
                runBlocking {
                    val out = observe()
                    RotationNextNotifier.publishCurrent()
                    val last = out.drain().last()
                    val snap = RotationNextNotifier.snapshot()
                    assertEquals(last.version, snap.version)
                    assertEquals(last.next, snap.next)
                    assertFalse(last.isSnapshot)
                }
            },
        ) { _, _ -> }

    private companion object {
        const val EPOCH_2020_MILLIS = 1_577_836_800_000L
    }
}
