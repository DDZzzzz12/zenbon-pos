package org.example.project.features.zBon

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.zBon.data.repository.ZBonSummaryRepositoryImpl
import org.example.project.features.zBon.domain.models.EmployeeZBonPaymentBreakdownRecord
import org.example.project.features.zBon.domain.models.EmployeeZBonSummaryRecord
import org.example.project.features.zBon.domain.models.NewEmployeeZBonPaymentBreakdown
import org.example.project.features.zBon.domain.models.NewEmployeeZBonSummary
import org.example.project.features.zBon.domain.models.NewTaxGroup
import org.example.project.features.zBon.domain.models.NewZBonPaymentSummary
import org.example.project.features.zBon.domain.models.NewZBonPromotionSummary
import org.example.project.features.zBon.domain.models.TaxGroupRecord
import org.example.project.features.zBon.domain.models.ZBonPaymentSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonPromotionSummaryRecord
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * Behaviour [ZBonSummaryRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database with the
 * fiscal schema per test through [newEngine].
 *
 * Fixture: shop 1, employees [ANNA] and [BERT], VAT keys `"19"`, `"7"`, `"0"`, payment types 1-3 and two closings, 10
 * and 20. The order test inserts its rows by raw SQL with explicit ids in the order 30, 10, 20, 40, 15, and with keys
 * and amounts whose own order differs from id order, so id order, insertion order, key order and value order are four
 * different answers.
 */
abstract class ZBonSummaryRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newRepository(engine: DatabaseEngine): ZBonSummaryRepository = ZBonSummaryRepositoryImpl(engine)

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: ZBonSummaryRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine)
        execute("INSERT INTO shop_info (shop_id) VALUES (1)")
        listOf(ANNA, BERT).forEach { execute("INSERT INTO employees (employee_id) VALUES ('$it')") }
        listOf("19", "7", "0").forEach { execute("INSERT INTO vat (id) VALUES ('$it')") }
        (1..3).forEach { execute("INSERT INTO payment_type (id) VALUES ($it)") }
        listOf(10L to 1L, 20L to 2L).forEach { (id, nummer) ->
            execute(
                "INSERT INTO zbon (zbon_id, shop_info_id, employee_id, start_time, end_time, cancelled_amount, " +
                    "total_pos_revenue, opening_balance, expenses, cash_revenue, closing_balance, created_at, zbon_nummer) " +
                    "VALUES ($id, 1, '$ANNA', ${at(1, 0).literal()}, ${at(2, 0).literal()}, '0', '0', '0', '0', '0', '0', " +
                    "${at(2, 0).literal()}, $nummer)",
            )
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun execute(sql: String) = inTransaction { engine.driver.execute(null, sql, 0) }

    private fun LocalDateTime.literal(): String = "'${LocalDateTimeTextAdapter.encode(this)}'"

    @Test
    fun `each table round-trips at scale 4`() {
        val created = at(3, 4, 5, 123_456)
        val (summaryId, otherSummaryId) =
            inTransaction {
                repository.insertTaxGroups(
                    listOf(
                        NewTaxGroup(10, "19", BigDecimal("1.5"), BigDecimal("-2.25"), BigDecimal("0")),
                        NewTaxGroup(20, "7", BigDecimal("123456789012345.6789"), BigDecimal("0.0001"), BigDecimal("-0.10")),
                    ),
                )
                repository.insertPaymentSummaries(
                    listOf(NewZBonPaymentSummary(10, 2, "EUR", BigDecimal("16.9")), NewZBonPaymentSummary(20, 3, "CHF", BigDecimal("-3"))),
                )
                repository.insertPromotionSummaries(
                    listOf(
                        NewZBonPromotionSummary(10, 77, "Happy Hour", "PERCENTAGE", 3, BigDecimal("4.5"), created),
                        NewZBonPromotionSummary(20, 78, "Stammgast", "FIXED_AMOUNT", 0, BigDecimal("0"), created),
                    ),
                )
                val first = repository.insertEmployeeSummary(NewEmployeeZBonSummary(10, UUID.fromString(BERT), BigDecimal("0.5"), BigDecimal("12"), created))
                val second = repository.insertEmployeeSummary(NewEmployeeZBonSummary(20, UUID.fromString(ANNA), BigDecimal("0"), BigDecimal("-1.25"), created))
                repository.insertBreakdowns(
                    listOf(
                        NewEmployeeZBonPaymentBreakdown(first, 1, "EUR", BigDecimal("7.7")),
                        NewEmployeeZBonPaymentBreakdown(second, 2, "USD", BigDecimal("-0.5")),
                    ),
                )
                first to second
            }

        inTransaction {
            val taxGroup = repository.taxGroupsOf(10).single()
            assertEquals(TaxGroupRecord(taxGroup.id, 10, "19", BigDecimal("1.5000"), BigDecimal("-2.2500"), BigDecimal("0.0000")), taxGroup)
            val otherTaxGroup = repository.taxGroupsOf(20).single()
            assertEquals(
                TaxGroupRecord(otherTaxGroup.id, 20, "7", BigDecimal("123456789012345.6789"), BigDecimal("0.0001"), BigDecimal("-0.1000")),
                otherTaxGroup,
            )

            val payment = repository.paymentSummariesOf(10).single()
            assertEquals(ZBonPaymentSummaryRecord(payment.id, 10, 2, "EUR", BigDecimal("16.9000")), payment)
            val otherPayment = repository.paymentSummariesOf(20).single()
            assertEquals(ZBonPaymentSummaryRecord(otherPayment.id, 20, 3, "CHF", BigDecimal("-3.0000")), otherPayment)

            val promotion = repository.promotionSummariesOf(10).single()
            assertEquals(ZBonPromotionSummaryRecord(promotion.id, 10, 77, "Happy Hour", "PERCENTAGE", 3, BigDecimal("4.5000"), created), promotion)
            val otherPromotion = repository.promotionSummariesOf(20).single()
            assertEquals(ZBonPromotionSummaryRecord(otherPromotion.id, 20, 78, "Stammgast", "FIXED_AMOUNT", 0, BigDecimal("0.0000"), created), otherPromotion)

            assertEquals(
                listOf(EmployeeZBonSummaryRecord(summaryId, 10, UUID.fromString(BERT), BigDecimal("0.5000"), BigDecimal("12.0000"), created)),
                repository.employeeSummariesOf(10),
            )
            assertEquals(
                listOf(EmployeeZBonSummaryRecord(otherSummaryId, 20, UUID.fromString(ANNA), BigDecimal("0.0000"), BigDecimal("-1.2500"), created)),
                repository.employeeSummariesOf(20),
            )

            val breakdowns = repository.breakdownsOf(listOf(summaryId, otherSummaryId))
            assertEquals(listOf(summaryId, otherSummaryId), breakdowns.keys.toList())
            val breakdown = breakdowns.getValue(summaryId).single()
            assertEquals(EmployeeZBonPaymentBreakdownRecord(breakdown.id, summaryId, 1, "EUR", BigDecimal("7.7000")), breakdown)
            val otherBreakdown = breakdowns.getValue(otherSummaryId).single()
            assertEquals(EmployeeZBonPaymentBreakdownRecord(otherBreakdown.id, otherSummaryId, 2, "USD", BigDecimal("-0.5000")), otherBreakdown)

            assertEquals(emptyList(), repository.taxGroupsOf(30))
            assertEquals(emptyList(), repository.paymentSummariesOf(30))
            assertEquals(emptyList(), repository.promotionSummariesOf(30))
            assertEquals(emptyList(), repository.employeeSummariesOf(30))
            assertEquals(emptyMap(), repository.breakdownsOf(listOf(otherSummaryId + 1000)))
            assertEquals(emptyMap(), repository.breakdownsOf(emptyList()))
        }
    }

    @Test
    fun `inserts keep the caller's order in the ids`() {
        inTransaction {
            repository.insertTaxGroups(
                listOf(
                    NewTaxGroup(10, "7", BigDecimal("3"), BigDecimal("0"), BigDecimal("3")),
                    NewTaxGroup(10, "19", BigDecimal("1"), BigDecimal("0"), BigDecimal("1")),
                    NewTaxGroup(10, "0", BigDecimal("2"), BigDecimal("0"), BigDecimal("2")),
                ),
            )
        }
        assertEquals(listOf("7", "19", "0"), inTransaction { repository.taxGroupsOf(10) }.map { it.vatId })
    }

    @Test
    fun `reads are per closing and id-ordered`() {
        // id, closing, key, amount: inserted in the order 30, 10, 20, 40, 15. For closing 10, id order is [10, 30, 40];
        // insertion order [30, 10, 40], key order [40, 10, 30] (by text "0" < "19" < "7"), amount order [30, 40, 10].
        val rows = listOf(Row(30, 10, "7", "1"), Row(10, 10, "19", "9"), Row(20, 20, "19", "4"), Row(40, 10, "0", "5"), Row(15, 20, "7", "2"))
        val paymentType = mapOf("7" to 3, "19" to 1, "0" to 2)
        val currency = mapOf("7" to "EUR", "19" to "USD", "0" to "CHF")
        val promotion = mapOf("7" to 7, "19" to 9, "0" to 5)
        val employee = mapOf("7" to BERT, "19" to ANNA, "0" to BERT)
        rows.forEach { r ->
            execute(
                "INSERT INTO tax_group (id, vat_id, net_amount, tax_amount, gross_amount, zbon_id) " +
                    "VALUES (${r.id}, '${r.key}', '${r.amount}', '0', '${r.amount}', ${r.zBonId})",
            )
            execute(
                "INSERT INTO zbon_payment_summary (id, zbon_id, payment_type_name, currency, amount) " +
                    "VALUES (${r.id}, ${r.zBonId}, ${paymentType[r.key]}, '${currency[r.key]}', '${r.amount}')",
            )
            execute(
                "INSERT INTO zbon_promotion_summary (id, zbon_id, promotion_id, promotion_name, discount_type, times_applied, " +
                    "total_deducted, created_at) VALUES (${r.id}, ${r.zBonId}, ${promotion[r.key]}, 'P${r.key}', 'PERCENTAGE', " +
                    "${r.id}, '${r.amount}', ${at(3, 0, 0, r.id.toInt()).literal()})",
            )
            execute(
                "INSERT INTO employee_zbon_summary (id, z_bon_id, employee_id, tips, total_revenue, created_at) " +
                    "VALUES (${r.id}, ${r.zBonId}, '${employee[r.key]}', '${r.amount}', '${r.amount}', ${at(3, 0).literal()})",
            )
        }
        // Breakdown id, summary: inserted in the order 300, 100, 200, 400, 150.
        listOf(300L to 30L, 100L to 10L, 200L to 20L, 400L to 30L, 150L to 10L).forEach { (id, summary) ->
            execute(
                "INSERT INTO employee_zbon_payment_breakdown (id, employee_zbon_summary_id, payment_type_id, currency, amount) " +
                    "VALUES ($id, $summary, ${id / 100 % 3 + 1}, 'EUR', '${500 - id}')",
            )
        }

        inTransaction {
            assertEquals(listOf(10L, 30L, 40L), repository.taxGroupsOf(10).map { it.id })
            assertEquals(listOf(15L, 20L), repository.taxGroupsOf(20).map { it.id })
            assertEquals(listOf("19", "7", "0"), repository.taxGroupsOf(10).map { it.vatId })
            assertEquals(listOf(BigDecimal("9.0000"), BigDecimal("1.0000"), BigDecimal("5.0000")), repository.taxGroupsOf(10).map { it.netAmount })

            assertEquals(listOf(10L, 30L, 40L), repository.paymentSummariesOf(10).map { it.id })
            assertEquals(listOf(15L, 20L), repository.paymentSummariesOf(20).map { it.id })
            assertEquals(listOf(1L, 3L, 2L), repository.paymentSummariesOf(10).map { it.paymentTypeId })

            assertEquals(listOf(10L, 30L, 40L), repository.promotionSummariesOf(10).map { it.id })
            assertEquals(listOf(15L, 20L), repository.promotionSummariesOf(20).map { it.id })
            assertEquals(listOf(9L, 7L, 5L), repository.promotionSummariesOf(10).map { it.promotionId })
            assertEquals(listOf(10, 30, 40), repository.promotionSummariesOf(10).map { it.timesApplied })

            assertEquals(listOf(10L, 30L, 40L), repository.employeeSummariesOf(10).map { it.id })
            assertEquals(listOf(15L, 20L), repository.employeeSummariesOf(20).map { it.id })

            val breakdowns = repository.breakdownsOf(listOf(30, 10, 20, 999))
            assertEquals(listOf(10L, 20L, 30L), breakdowns.keys.toList())
            assertEquals(listOf(100L, 150L), breakdowns.getValue(10).map { it.id })
            assertEquals(listOf(200L), breakdowns.getValue(20).map { it.id })
            assertEquals(listOf(300L, 400L), breakdowns.getValue(30).map { it.id })
            assertEquals(listOf(BigDecimal("200.0000"), BigDecimal("100.0000")), breakdowns.getValue(30).map { it.amount })
            assertEquals(listOf(10L), repository.breakdownsOf(listOf(10)).keys.toList())
        }
    }

    @Test
    fun `breakdownsOf groups by summary and chunks past 500 ids`() {
        val count = 1_203
        val summaryIds =
            inTransaction {
                (0 until count).map { i ->
                    repository.insertEmployeeSummary(
                        NewEmployeeZBonSummary(10, UUID.fromString(if (i % 2 == 0) ANNA else BERT), BigDecimal(i), BigDecimal(i), at(3, 0)),
                    )
                }
            }
        // Every third summary gets no breakdown; the others two, written in two passes over the summaries in
        // descending order, so one summary's two rows are far apart in id and the chunks interleave.
        val withRows = summaryIds.filterIndexed { i, _ -> i % 3 != 0 }
        inTransaction {
            listOf("1", "2").forEach { pass ->
                repository.insertBreakdowns(
                    withRows.reversed().map { NewEmployeeZBonPaymentBreakdown(it, pass.toLong(), "EUR", BigDecimal("$it.$pass")) },
                )
            }
        }

        val requested = summaryIds.shuffled(java.util.Random(7)) + summaryIds.take(5) + listOf(-1L, 999_999L)
        val breakdowns = inTransaction { repository.breakdownsOf(requested) }

        assertEquals(withRows, breakdowns.keys.toList())
        withRows.forEach { id ->
            val rows = breakdowns.getValue(id)
            assertEquals(listOf(1L, 2L), rows.map { it.paymentTypeId }, "summary $id")
            assertEquals(listOf(BigDecimal("$id.1000"), BigDecimal("$id.2000")), rows.map { it.amount }, "summary $id")
            assertEquals(rows.map { it.id }.sorted(), rows.map { it.id }, "summary $id in id order")
            assertEquals(setOf(id), rows.map { it.summaryId }.toSet())
        }
    }

    @Test
    fun `a payment summary naming an unknown payment type name is refused by the FK`() {
        assertFails { inTransaction { repository.insertPaymentSummaries(listOf(NewZBonPaymentSummary(10, 999, "EUR", BigDecimal.ONE))) } }
        assertFails {
            execute("INSERT INTO zbon_payment_summary (zbon_id, payment_type_name, currency, amount) VALUES (10, 999, 'EUR', '1')")
        }
        assertEquals(emptyList(), inTransaction { repository.paymentSummariesOf(10) })

        inTransaction { repository.insertPaymentSummaries(listOf(NewZBonPaymentSummary(10, 3, "EUR", BigDecimal.ONE))) }
        assertEquals(listOf(3L), inTransaction { repository.paymentSummariesOf(10) }.map { it.paymentTypeId })
    }

    private data class Row(
        val id: Long,
        val zBonId: Long,
        val key: String,
        val amount: String,
    )

    private companion object {
        const val ANNA = "00000000-0000-0000-0000-00000000000a"
        const val BERT = "00000000-0000-0000-0000-00000000000b"

        fun at(
            day: Int,
            hour: Int,
            second: Int = 0,
            micros: Int = 0,
        ) = LocalDateTime(2026, 3, day, hour, 0, second, micros * 1_000)
    }
}
