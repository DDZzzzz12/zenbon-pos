package org.example.project.features.setup

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.platform.shopInfoService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A `SHOP_INFO` hint must reach subscribers only after the change is committed: a client that reacts
 * to the hint by re-reading the shop (on its own connection) has to see the new value. On TestDb.
 */
@Tag("testdb")
@DisplayName("ShopInfo — notifications fire after commit")
class ShopInfoNotifyAfterCommitTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        NotificationHub.resetForTest()
        db.close()
    }

    /** A subscriber that, at the instant a frame is offered, reads the shop on a fresh thread/connection. */
    private class ReadingSubscriber(
        private val sql: TestSql,
        private val shopId: Long,
        private val delegate: Channel<OutgoingFrame> = Channel(Channel.UNLIMITED),
    ) : SendChannel<OutgoingFrame> by delegate {
        @Volatile var phoneSeenByOtherConnection: String? = null

        override fun trySend(element: OutgoingFrame) =
            run {
                val message = (element as? OutgoingFrame.Event)?.event?.message
                if (message is NotificationDto.DataChangeNotificationDto &&
                    message.entityType == ChangeEntityType.SHOP_INFO &&
                    message.operation == DataChangeOperation.UPDATED
                ) {
                    thread {
                        phoneSeenByOtherConnection = sql.strings("SELECT shop_phone FROM shop_info WHERE shop_id = ?", shopId).singleOrNull()
                    }.join()
                }
                delegate.trySend(element)
            }
    }

    @Test
    fun updateNotifiesOnlyAfterTheRowIsVisibleToOtherConnections() =
        runBlocking {
            val adminId =
                db.seed
                    .admin()
                    .id
                    .toString()
            val shopId = db.seed.shop(shopName = "Cafe", shopAddress = "Main 1").shopId
            val subscriber = ReadingSubscriber(db.sql, shopId)
            NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = subscriber)

            db.shopInfoService().updateShopInfo(adminId, shopId, ShopInfoDto.UpdateShopInfoRequestDto(shopPhone = "030-99999"))

            assertNotNull(subscriber.phoneSeenByOtherConnection, "the SHOP_INFO UPDATED hint was never delivered")
            assertEquals("030-99999", subscriber.phoneSeenByOtherConnection)
        }
}
