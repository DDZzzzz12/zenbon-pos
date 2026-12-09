package org.example.project.features.promotion

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.features.bill.data.service.scaleDeductionsToCap
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.promotion.data.repository.PromotionRepositoryImpl
import org.example.project.features.promotion.data.service.PromotionServiceImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Round-3 INV-F3: percentage promotions must be bounded 0..100 at the source, AND when the
 * legacy cap engages in [org.example.project.features.bill.data.service.BillServiceImpl] the
 * per-row `bill_promotion.deducted_amount` audit values must be scaled so their Σ equals the
 * capped `bill.promotionAmount`. Otherwise the DSFinV-K export's Rabatt lines (derived from
 * deductedAmount) disagree with the header UMS_BRUTTO (derived from the capped promotionAmount).
 *
 * On TestDb (step 5 S4e): the service runs over the TestDb engine's repositories; the scaling case calls the amount
 * overload `BillServiceImpl` itself uses (the entity overload is an Exposed artefact no main code calls).
 */
@Tag("testdb")
@DisplayName("Promotion cap consistency (INV-F3)")
class PromotionCapConsistencyTest {
    private lateinit var db: TestDbScope
    private lateinit var service: PromotionServiceImpl

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        service =
            PromotionServiceImpl(
                PromotionRepositoryImpl(db.engine),
                db.seed.repository<ProductRepository>(),
                db.seed.repository<EmployeeRepository>(),
                db.engine.transactor,
            )
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `creating a percentage promotion above 100 percent is rejected as 422`() =
        runBlocking {
            val adminId =
                db.seed
                    .admin()
                    .id
                    .toString()
            val now = currentTimeStamp().toString()

            val ex =
                assertFailsWith<PosException> {
                    service.createPromotion(
                        employeeId = adminId,
                        request =
                            PromotionDto.CreatePromotionRequestDto(
                                name = "150 percent off",
                                discountType = DiscountType.PERCENTAGE.name,
                                discountValue = "150.0",
                                scope = PromotionScope.BILL_WIDE.name,
                                validFrom = now,
                            ),
                    )
                }
            assertEquals(HttpStatusCode.UnprocessableEntity, ex.httpStatus)
            assertTrue(
                ex.message?.contains("0") == true && ex.message?.contains("100") == true,
                "message should mention the 0-100 percent range; got: ${ex.message}",
            )
            Unit
        }

    @Test
    fun `creating a percentage promotion within 0 to 100 succeeds`() =
        runBlocking {
            val adminId =
                db.seed
                    .admin()
                    .id
                    .toString()
            val now = currentTimeStamp().toString()

            val dto =
                service.createPromotion(
                    employeeId = adminId,
                    request =
                        PromotionDto.CreatePromotionRequestDto(
                            name = "50 percent off",
                            discountType = DiscountType.PERCENTAGE.name,
                            discountValue = "50.0",
                            scope = PromotionScope.BILL_WIDE.name,
                            validFrom = now,
                        ),
                )
            assertEquals("50 percent off", dto.name)
            assertEquals(DiscountType.PERCENTAGE.name, dto.discountType)
        }

    @Test
    fun `negative percentage promotion is rejected as 422`() =
        runBlocking {
            val adminId =
                db.seed
                    .admin()
                    .id
                    .toString()
            val now = currentTimeStamp().toString()

            val ex =
                assertFailsWith<PosException> {
                    service.createPromotion(
                        employeeId = adminId,
                        request =
                            PromotionDto.CreatePromotionRequestDto(
                                name = "negative off",
                                discountType = DiscountType.PERCENTAGE.name,
                                discountValue = "-5",
                                scope = PromotionScope.BILL_WIDE.name,
                                validFrom = now,
                            ),
                    )
                }
            assertEquals(HttpStatusCode.UnprocessableEntity, ex.httpStatus)
            Unit
        }

    @Test
    fun `scaling caps the bill promotion rows so their sum equals the capped total`() {
        // Legacy data: a 100.00 bill whose two bill-wide promotion rows deduct MORE than the bill amount,
        // 70.00 + 60.00 = 130.00 (cap engages).
        val rowA = BigDecimal("70.00")
        val rowB = BigDecimal("60.00")
        val uncappedTotal = rowA + rowB // 130.00
        val cap = BigDecimal("100.00")

        val (scaledA, scaledB) = scaleDeductionsToCap(listOf(rowA, rowB), cap, uncappedTotal)

        val sum = scaledA + scaledB
        assertEquals(
            0,
            sum.compareTo(cap),
            "Σ scaled deductedAmount must equal the capped total; got $sum vs $cap (rowA=$scaledA, rowB=$scaledB)",
        )
        // Both rows scaled at 2 decimals; last row absorbs the rounding remainder.
        assertEquals(2, scaledA.scale())
        assertEquals(2, scaledB.scale())
    }
}
