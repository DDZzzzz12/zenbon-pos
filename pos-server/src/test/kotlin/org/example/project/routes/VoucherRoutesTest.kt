package org.example.project.routes

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.http.content.*
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.voucher.VoucherStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.fiscal.paymentRow
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.routes.terminalPrincipal
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.services.asLocalDateTime
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.uuid
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

@DisplayName("Voucher Routes")
@Tag("testdb")
class VoucherRoutesTest {
    /**
     * Seeds three vouchers that pin two server-side fixes with no prior test coverage:
     *
     * 1. `VoucherRepositoryImpl.getVoucherStatistics` (commit d0fc06f74) — `activeVouchers` and
     *    `totalValueRemaining` must both use `status == ACTIVE && fullyRedeemedAt IS NULL`, so an
     *    invalidated-but-never-fully-redeemed voucher doesn't inflate the count without inflating
     *    the value.
     * 2. `VoucherServiceImpl.getVoucherRedemptionHistory` (commit aae26ac65) — `remainingValueAfter`
     *    must be accumulated oldest-first from `originalValue`, not read from the voucher's
     *    (constant) current balance.
     *
     * V1 (50.00, ACTIVE): redeemed 20.00 then 10.00, remaining 20.00 — still ACTIVE, not fully
     * redeemed. V2 (25.00, ACTIVE): fully redeemed (25.00), remaining 0.00, `fullyRedeemedAt` set.
     * V3 (100.00, INVALIDATED): never redeemed, remaining 100.00.
     */
    private fun seedVoucherStatisticsFixture(db: TestDbScope): VoucherFixture {
        val baseTime = LocalDateTime(2026, 1, 1, 10, 0, 0)
        val redeemedAt1 = baseTime
        val redeemedAt2 = LocalDateTime(2026, 1, 1, 10, 30, 0)
        val fullyRedeemedAt = LocalDateTime(2026, 1, 1, 10, 45, 0)

        val admin = db.seed.admin()
        db.seed.shop()
        val vats = db.seed.defaultVatRates()
        val voucherType = db.seed.paymentType("Voucher", isCash = false, isVoucher = true)
        val category = db.seed.category("Voucher Stats Cat")
        val product = db.seed.createProduct(category.id, "Voucher Stats Product", "VSP001")
        val tws = db.seed.tableWithSession("VS1")

        val vat19 = vats[0]

        // The bill the vouchers were sold on. Every real voucher line is reachable from its order
        // (table voucher) or its bill (counter sale); VoucherResponseDto resolves the issuing
        // employee through that link, so a line with neither cannot be listed.
        val issueBill = db.seed.billRow(admin.id, tws.sessionId, "VSTAT-ISSUE", billAmount = "175.00", startTime = baseTime)

        fun newVoucherOrderItem(price: String): Long {
            val id = db.seed.orderLine(tws.sessionId, product.id, vat19, unitPrice = price, status = ItemStatus.PAID)
            db.seed.rows.update("t_order_item", mapOf("bill_id" to issueBill), mapOf("id" to id))
            return id
        }

        fun newRedemptionPayment(
            billNumber: String,
            amount: String,
            time: LocalDateTime,
        ): Long {
            val bill = db.seed.billRow(admin.id, tws.sessionId, billNumber, billAmount = amount, startTime = time)
            return db.seed.paymentRow(bill, voucherType.id, amount, time)
        }

        fun voucher(
            orderItemId: Long,
            number: String,
            original: String,
            remaining: String,
            status: VoucherStatus,
            fullyRedeemed: LocalDateTime? = null,
        ): Long =
            db.seed.rows.insert(
                "voucher",
                "order_item_id" to orderItemId,
                "voucher_number" to number,
                "original_value" to original,
                "remaining_value" to remaining,
                "created_at" to baseTime,
                "status" to status,
                "fully_redeemed_at" to fullyRedeemed,
            )

        fun redeem(
            voucherId: Long,
            paymentId: Long,
            amount: String,
            at: LocalDateTime,
            number: String,
        ) = db.seed.rows.insert(
            "voucher_redeem",
            "voucher_id" to voucherId,
            "payment_id" to paymentId,
            "redeem_amount" to amount,
            "redeemed_at" to at,
            "voucher_type" to VoucherSourceType.INTERNAL,
            "voucher_number" to number,
        )

        // V1: 50.00 issued, redeemed 20.00 then 10.00 -> remaining 20.00, still ACTIVE.
        val v1 = voucher(newVoucherOrderItem("50.00"), "VSTAT-V1", "50.00", "20.00", VoucherStatus.ACTIVE)
        redeem(v1, newRedemptionPayment("VSTAT-B1", "20.00", redeemedAt1), "20.00", redeemedAt1, "VSTAT-V1")
        redeem(v1, newRedemptionPayment("VSTAT-B2", "10.00", redeemedAt2), "10.00", redeemedAt2, "VSTAT-V1")

        // V2: 25.00 issued, fully redeemed -> remaining 0.00, fullyRedeemedAt set.
        val v2 = voucher(newVoucherOrderItem("25.00"), "VSTAT-V2", "25.00", "0.00", VoucherStatus.ACTIVE, fullyRedeemedAt)
        redeem(v2, newRedemptionPayment("VSTAT-B3", "25.00", fullyRedeemedAt), "25.00", fullyRedeemedAt, "VSTAT-V2")

        // V3: 100.00 issued, invalidated, never redeemed -> remaining 100.00.
        voucher(newVoucherOrderItem("100.00"), "VSTAT-V3", "100.00", "100.00", VoucherStatus.INVALIDATED)

        return VoucherFixture(voucherNumber = "VSTAT-V1", redeemedAt1 = redeemedAt1, redeemedAt2 = redeemedAt2)
    }

    private data class VoucherFixture(
        val voucherNumber: String,
        val redeemedAt1: LocalDateTime,
        val redeemedAt2: LocalDateTime,
    )

    @Nested
    @DisplayName("GET /api/vouchers/statistics")
    inner class GetStatistics {
        @Test
        fun `returns 200 with statistics`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response = client.get("/api/vouchers/statistics") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status)
            }

        @Test
        fun `active count and remaining value share the same ACTIVE and not-fully-redeemed predicate`() =
            testDbApp(
                setupData = { db -> seedVoucherStatisticsFixture(db) },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response = client.get("/api/vouchers/statistics") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")

                val dto = testJson.decodeFromString<VoucherDto.VoucherStatisticsDto>(response.bodyAsText())

                assertEquals(3L, dto.totalVouchers, "totalVouchers")
                // V1 only: V2 is fully redeemed, V3 is invalidated. Without the fix this would be 2
                // (V1 + V3), because `fullyRedeemedAt IS NULL` alone doesn't exclude INVALIDATED.
                assertEquals(1L, dto.activeVouchers, "activeVouchers")
                assertEquals(1L, dto.fullyRedeemedVouchers, "fullyRedeemedVouchers")
                assertEquals(1L, dto.invalidatedVouchers, "invalidatedVouchers")
                assertEquals("175.00", dto.totalValueIssued, "totalValueIssued")
                // V1 only (20.00) — the value side of the same predicate.
                assertEquals("20.00", dto.totalValueRemaining, "totalValueRemaining")
                assertEquals("100.00", dto.totalValueInvalidated, "totalValueInvalidated")
                // Derived as issued - remaining - invalidated = 175 - 20 - 100 = 55, which
                // independently equals the actual redemptions: 20.00 + 10.00 + 25.00 = 55.00.
                assertEquals("55.00", dto.totalValueRedeemed, "totalValueRedeemed")
                // Resolved server-side from ConfigKey.DEFAULT_CURRENCY (IShopConfigurationManager),
                // not a client-side constant — see VoucherServiceImpl.getVoucherStatistics.
                assertEquals("EUR", dto.currency, "currency")
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                val response = client.get("/api/vouchers/statistics")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    /**
     * T5-2: `747923678` dropped both routes as "no client caller" while the web back office's
     * Gutscheine screen (`KtorVoucherApiClient`) was calling them, so its "Aktive Gutscheine" tab and
     * number search failed. Pinned end to end here so a future spec clean-up cannot drop them again.
     */
    @Nested
    @DisplayName("GET /api/vouchers/active and /search")
    inner class ActiveAndSearch {
        @Test
        fun `active lists only vouchers still carrying a balance`() =
            testDbApp(
                setupData = { db -> seedVoucherStatisticsFixture(db) },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response = client.get("/api/vouchers/active?limit=50&offset=0") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")

                val numbers =
                    testJson
                        .decodeFromString<List<VoucherDto.VoucherResponseDto>>(response.bodyAsText())
                        .map { it.voucherNumber }
                // V2 is fully redeemed, V3 invalidated: only V1 (20.00 left) is outstanding.
                assertEquals(listOf("VSTAT-V1"), numbers)
            }

        @Test
        fun `search matches the voucher number case-insensitively`() =
            testDbApp(
                setupData = { db -> seedVoucherStatisticsFixture(db) },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response = client.get("/api/vouchers/search?q=vstat-v3&limit=50&offset=0") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")

                val numbers =
                    testJson
                        .decodeFromString<List<VoucherDto.VoucherResponseDto>>(response.bodyAsText())
                        .map { it.voucherNumber }
                assertEquals(listOf("VSTAT-V3"), numbers, "search is not limited to active vouchers")
            }

        @Test
        fun `search without a term is refused with 400`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                assertEquals(HttpStatusCode.BadRequest, client.get("/api/vouchers/search") { bearerAuth(token) }.status)
                assertEquals(HttpStatusCode.BadRequest, client.get("/api/vouchers/search?q=%20") { bearerAuth(token) }.status)
            }

        @Test
        fun `a terminal device is refused the shop-wide list`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    db.seed.terminalPrincipal()
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsTerminal(client)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/vouchers/active") { bearerAuth(token) }.status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/vouchers/search?q=V") { bearerAuth(token) }.status)
                // Control: the same principal is not refused a VOUCHER_READ route, so the 403 above is the
                // VOUCHER_REPORT gate and not a principal that reaches nothing.
                val control = client.get("/api/vouchers/number/NOPE/redemption-history") { bearerAuth(token) }
                kotlin.test.assertNotEquals(HttpStatusCode.Forbidden, control.status, "body: ${control.bodyAsText()}")
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/vouchers/active").status)
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/vouchers/search?q=V").status)
            }
    }

    @Nested
    @DisplayName("GET /api/vouchers/created-by-date")
    inner class GetCreatedByDate {
        @Test
        fun `returns 400 when dates missing`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response = client.get("/api/vouchers/created-by-date") { bearerAuth(token) }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 400 when startDate missing`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response = client.get("/api/vouchers/created-by-date?endDate=2026-12-31") { bearerAuth(token) }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 400 when endDate missing`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response = client.get("/api/vouchers/created-by-date?startDate=2026-01-01") { bearerAuth(token) }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 200 with valid date range`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get(
                        "/api/vouchers/created-by-date?startDate=2026-01-01T00:00:00&endDate=2026-12-31T23:59:59",
                    ) { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status)
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                val response = client.get("/api/vouchers/created-by-date?startDate=2026-01-01T00:00:00&endDate=2026-12-31T23:59:59")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    @DisplayName("GET /api/vouchers/redeemed-by-date")
    inner class GetRedeemedByDate {
        /**
         * admin20 FAIL-B20: the Gutscheine tiles counted redemptions a Zahlartwechsel had reversed,
         * so they disagreed with the Z-Bon. The list still carries the reversed row — it happened —
         * but flags it with the Storno bill and its reason, and `stands` is false for it only.
         */
        @Test
        fun `a reversed redemption is listed with its Storno and does not stand`() =
            testDbApp(
                setupData = { db ->
                    seedVoucherStatisticsFixture(db)
                    val original = db.sql.rows("SELECT * FROM bill WHERE bill_number = ?", "VSTAT-B2").single()
                    val storno =
                        db.seed.billRow(
                            employeeId = original.uuid("employee_id"),
                            sessionId = original.long("table_session"),
                            billNumber = "VSTAT-B2-STORNO",
                            billAmount = (original.decimal("bill_amount")).negate().toPlainString(),
                            paidAmount = (original.decimal("paid_amount")).negate().toPlainString(),
                            startTime = original["start_time"].asLocalDateTime()!!,
                            endTime = original["end_time"].asLocalDateTime()!!,
                            extra = listOf("deleted_bill_id" to original.long("id"), "storno_reason" to StornoReason.ZAHLARTWECHSEL),
                        )
                    val redeemId =
                        db.sql.long(
                            "SELECT r.id FROM voucher_redeem r JOIN payment p ON p.id = r.payment_id JOIN bill b ON b.id = p.bill_id " +
                                "WHERE b.bill_number = ?",
                            "VSTAT-B2",
                        )
                    db.seed.rows.update("voucher_redeem", mapOf("reversed_by_bill_id" to storno), mapOf("id" to redeemId))
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get(
                        "/api/vouchers/redeemed-by-date?startDate=2026-01-01T00:00:00&endDate=2026-12-31T23:59:59",
                    ) { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")

                val rows = testJson.decodeFromString<List<VoucherDto.VoucherRedemptionSummaryDto>>(response.bodyAsText())
                assertEquals(3, rows.size, "the reversed redemption is still listed")
                val reversed = rows.single { it.billNumber == "VSTAT-B2" }
                assertEquals("VSTAT-B2-STORNO", reversed.reversedByBillNumber)
                assertEquals(StornoReason.ZAHLARTWECHSEL, reversed.reversalReason)
                assertEquals(false, reversed.stands)
                assertEquals(
                    listOf("VSTAT-B1", "VSTAT-B3"),
                    rows.filter { it.stands }.map { it.billNumber }.sorted(),
                    "only the untouched redemptions stand",
                )
                assertEquals(
                    BigDecimal("45.00"),
                    rows.filter { it.stands }.sumOf { BigDecimal(it.redeemedAmount) },
                    "20.00 + 25.00 — the reversed 10.00 does not count, as on the Z-Bon",
                )
            }

        @Test
        fun `returns 400 when dates missing`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response = client.get("/api/vouchers/redeemed-by-date") { bearerAuth(token) }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 200 with valid date range`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get(
                        "/api/vouchers/redeemed-by-date?startDate=2026-01-01T00:00:00&endDate=2026-12-31T23:59:59",
                    ) { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status)
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                val response = client.get("/api/vouchers/redeemed-by-date?startDate=2026-01-01T00:00:00&endDate=2026-12-31T23:59:59")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    @DisplayName("POST /api/vouchers")
    inner class CreateVoucher {
        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                val response =
                    client.post("/api/vouchers") {
                        setBody(TextContent("{}", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `returns 400 for invalid request`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.post("/api/vouchers") {
                        bearerAuth(token)
                        setBody(TextContent("not json", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    @Nested
    @DisplayName("GET /api/vouchers/number/{voucherNumber}/redemption-history")
    inner class GetRedemptionHistory {
        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                val response = client.get("/api/vouchers/number/V001/redemption-history")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `remainingValueAfter is accumulated oldest-first from originalValue`() {
            lateinit var fixture: VoucherFixture
            testDbApp(
                setupData = { db -> fixture = seedVoucherStatisticsFixture(db) },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/vouchers/number/${fixture.voucherNumber}/redemption-history") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")

                val dto = testJson.decodeFromString<VoucherDto.VoucherRedemptionHistoryDto>(response.bodyAsText())
                assertEquals(fixture.voucherNumber, dto.voucherNumber)
                assertEquals(2, dto.redemptions.size, "redemptions.size")

                // Repository returns redeemedAt DESC — newest (10.00 @ redeemedAt2) first, then the
                // 20.00 @ redeemedAt1. The old broken code read the constant current balance for
                // every row (40.00 / 30.00); the fix accumulates oldest-first from originalValue.
                val newest = dto.redemptions[0]
                assertEquals("10.00", newest.redeemedAmount, "newest.redeemedAmount")
                assertEquals("20.00", newest.remainingValueAfter, "newest.remainingValueAfter")
                assertEquals("VSTAT-B2", newest.billNumber, "newest.billNumber")
                assertEquals("ADM001", newest.employeeNumber, "newest.employeeNumber")

                val oldest = dto.redemptions[1]
                assertEquals("20.00", oldest.redeemedAmount, "oldest.redeemedAmount")
                assertEquals("30.00", oldest.remainingValueAfter, "oldest.remainingValueAfter")
                assertEquals("VSTAT-B1", oldest.billNumber, "oldest.billNumber")
                assertEquals("ADM001", oldest.employeeNumber, "oldest.employeeNumber")
            }
        }
    }

    @Nested
    @DisplayName("POST /api/vouchers/validate")
    inner class ValidateVoucher {
        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, _ ->
                val response =
                    client.post("/api/vouchers/validate") {
                        setBody(TextContent("{}", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `returns 400 for invalid request`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.post("/api/vouchers/validate") {
                        bearerAuth(token)
                        setBody(TextContent("not json", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }
}
