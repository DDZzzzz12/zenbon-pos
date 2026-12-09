package org.example.project.features.bill

import io.ktor.client.HttpClient
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.SeededBillPayloadScenarios
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Every bill read route answers exactly what the entity-based read path answered (captured on 39840334c): the list,
 * by id, by number, by TSE transaction number, by table session, the summaries, the search (with and without amount
 * bounds, and paged across them) and the statistics.
 *
 * The seed is [BillReadFixture]. Child rows come in several per bill: two VAT rows and two promotions on the first
 * sale, two payments on the voucher sale, and a refunded payment updated after later payments were written. It ran on
 * H2 until step 5 S4e and runs on TestDb (embedded Postgres) since; that child rows come by id on every engine is
 * pinned by the repository contracts (SQLite and Postgres legs, rows rewritten so heap order differs from id order).
 *
 * Ids, timestamps and the date part of bill numbers are masked; employee ids in map keys become employee numbers. The
 * expected JSON is the resource `bill/bill-read-parity.txt`.
 */
@Tag("testdb")
@DisplayName("Bill read routes answer today's JSON (parity)")
class BillReadParityTest {
    private val scenarios = SeededBillPayloadScenarios()
    private val fixture = BillReadFixture(scenarios)

    @AfterEach
    fun reset() {
        BillNumberTracker.clearAll()
    }

    @Test
    fun `every bill read route answers today's JSON`() =
        scenarios.app { client, db ->
            try {
                val reads = readAll(client, db)
                assertEquals(EXPECTED.keys, reads.keys)
                for ((name, json) in reads) assertEquals(EXPECTED.getValue(name), json, name)
            } finally {
                scenarios.resetCurrency()
            }
        }

    private suspend fun readAll(
        client: HttpClient,
        db: TestDbScope,
    ): Map<String, String> {
        val seed = fixture.seed(client, db)
        val today = currentTimeStamp().date
        val window = "startDate=${today.atTime(0, 0)}&endDate=${today.plus(1, DateTimeUnit.DAY).atTime(0, 0)}"
        val paths =
            linkedMapOf(
                "all" to "/api/v1/bills",
                "allWithDeleted" to "/api/v1/bills?includeDeleted=true",
                "byNumber" to "/api/v1/bills/number/${seed.voucherNumber}",
                "byTseTransaction" to "/api/v1/bills/tse-transaction/4711",
                "session" to "/api/v1/bills/table-session/${seed.empSessionId}",
                "sessionWithDeleted" to "/api/v1/bills/table-session/${seed.empSessionId}?includeDeleted=true",
                "summaries" to "/api/v1/bills/summaries",
                "summariesWithDeletedPage" to "/api/v1/bills/summaries?includeDeleted=true&offset=1&limit=4",
                "search" to "/api/v1/bills/search?includeDeleted=true",
                "searchTraining" to "/api/v1/bills/search?includeTraining=true",
                "searchAmounts" to "/api/v1/bills/search?includeDeleted=true&minAmount=10&maxAmount=25",
                "searchAmountsPage" to "/api/v1/bills/search?includeDeleted=true&minAmount=10&maxAmount=25&offset=1&limit=2",
                "statistics" to "/api/v1/bills/statistics?$window",
                "statisticsWithDeleted" to "/api/v1/bills/statistics?$window&includeDeleted=true",
            )
        for ((name, id) in seed.ids) paths["byId:$name"] = "/api/v1/bills/$id"
        val employeeNumbers =
            db.sql.rows("SELECT employee_id, employee_number FROM employees").associate {
                it["employee_id"].toString() to
                    it["employee_number"] as String
            }
        return paths.mapValues { (_, path) -> normalised(scenarios.get(client, seed.reader, path), employeeNumbers) }
    }

    private fun normalised(
        body: String,
        employeeNumbers: Map<String, String>,
    ): String {
        var text = mask(testJson.parseToJsonElement(body)).toString().replace(BILL_NUMBER_DATE, "RE-*-")
        for ((id, number) in employeeNumbers) text = text.replace(id, "emp:$number")
        return text
    }

    private fun mask(element: JsonElement): JsonElement =
        when (element) {
            is JsonObject -> JsonObject(element.mapValues { (key, value) -> if (volatile(key)) maskValue(value) else mask(value) })
            is JsonArray -> JsonArray(element.map(::mask))
            else -> element
        }

    private fun maskValue(value: JsonElement): JsonElement =
        when (value) {
            is JsonNull -> value
            is JsonPrimitive -> MASK
            is JsonArray -> JsonArray(value.map(::maskValue))
            is JsonObject -> mask(value)
        }

    /**
     * Ids, numbers and timestamps. Kept: the first order's start time (fixed by the seed) and a Storno's
     * `deletedBillId`, which carries the original's bill number.
     */
    private fun volatile(key: String): Boolean =
        key !in KEPT &&
            (
                key == "id" ||
                    key.endsWith("Id") ||
                    key.endsWith("Ids") ||
                    key == "orderNumber" ||
                    listOf("time", "Time", "date", "Date", "At").any { key.contains(it) }
            )

    private companion object {
        val MASK = JsonPrimitive("*")
        val BILL_NUMBER_DATE = Regex("""RE-\d{6}-""")
        val KEPT = setOf("firstOrderTseStartTime", "deletedBillId")

        /** The captured JSON per read (`bill/bill-read-parity.txt`: `<name><TAB><json>` per line, `#` comments). */
        val EXPECTED: Map<String, String> by lazy {
            val text = checkNotNull(BillReadParityTest::class.java.getResource("/bill/bill-read-parity.txt")).readText()
            text
                .lines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .associate { line -> line.substringBefore('\t') to line.substringAfter('\t') }
        }
    }
}
