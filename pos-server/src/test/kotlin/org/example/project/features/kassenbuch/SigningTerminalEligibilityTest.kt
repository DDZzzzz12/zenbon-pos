package org.example.project.features.kassenbuch

import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.features.kassenbuch.domain.SigningTerminalEligibility
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("testdb")
class SigningTerminalEligibilityTest {
    private lateinit var db: TestDbScope
    private var shopId = 0L

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shopId = db.seed.shop().shopId
    }

    @AfterEach
    fun teardown() = db.close()

    /** A till with chosen flags (the H2 `Terminal.new`), of shop [ofShop] (null = no shop); its id. */
    private fun till(
        role: TerminalRole = TerminalRole.CASHIER,
        active: Boolean = true,
        fiscal: Boolean = true,
        registered: Boolean = true,
        ofShop: Long? = shopId,
    ): Long =
        db.fiscalRows.terminal(
            clientId = "TER-${System.nanoTime() % 100000}",
            deviceId = "dev-${System.nanoTime()}",
            name = "Kasse",
            isActive = active,
            fiscal = fiscal,
            tseClientRegistered = registered,
            role = role.name,
            shopId = ofShop,
        )

    private fun reason(terminalId: Long) =
        db.seed.read {
            val record = db.seed.repository<TerminalRepository>().findById(terminalId)!!
            SigningTerminalEligibility.reasonIneligible(record, shopId, TseMode.NORMAL)
        }

    @Test
    fun `a fit CASHIER till of the shop is eligible`() = assertNull(reason(till()))

    @Test
    fun `an order station is not`() = assertEquals("not a CASHIER till", reason(till(role = TerminalRole.ORDER_STATION)))

    @Test
    fun `an inactive till is not`() = assertEquals("INACTIVE", reason(till(active = false)))

    @Test
    fun `a non-fiscal till is not`() = assertEquals("NOT_FISCAL", reason(till(fiscal = false)))

    @Test
    fun `an unregistered till is not`() = assertEquals("NOT_REGISTERED", reason(till(registered = false)))

    @Test
    fun `a till of another shop is not`() {
        val other = db.seed.shop().shopId
        assertEquals("belongs to another shop", reason(till(ofShop = other)))
    }

    @Test
    fun `a till without a shop is treated as the default shop's`() = assertNull(reason(till(ofShop = null)))
}
