package org.example.project.features.contract

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.contract.ContractDto
import org.example.project.features.contract.domain.service.ContractService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals

/**
 * The scale a contract's money columns store and return. `DECIMAL(x, 4)` pads a short input to four
 * places and rounds a longer one half up; the reads must keep doing both after the storage moves.
 */
@Tag("testdb")
@DisplayName("Contract decimal storage")
class ContractDecimalStorageTest {
    private lateinit var db: TestDbScope

    private fun bind(scope: TestDbScope) {
        db = scope
    }

    private fun service() = GlobalContext.get().get<ContractService>()

    private fun request(
        expectedAmount: String? = null,
        tolerancePct: String? = null,
        toleranceAbs: String? = null,
    ) = ContractDto.CreateRequestDto(
        name = "Miete",
        interval = "MONTHLY",
        dueDay = 1,
        startDate = "2026-01-01",
        expectedAmount = expectedAmount,
        tolerancePct = tolerancePct,
        toleranceAbs = toleranceAbs,
    )

    private fun updateOf(expectedAmount: String?) =
        ContractDto.UpdateRequestDto(
            name = "Miete",
            interval = "MONTHLY",
            dueDay = 1,
            startDate = "2026-01-01",
            expectedAmount = expectedAmount,
        )

    @Test
    fun `a short-scale amount reads back at scale 4`() {
        testDbApp(setupData = { db ->
            bind(db)
            db.seed.shop()
        }) { _, _ ->
            val id = runBlocking { service().create(request("850", "5", "2.5")) }.id

            val fetched = runBlocking { service().get(id) }
            assertEquals("850.0000", fetched.expectedAmount)
            assertEquals("5.0000", fetched.tolerancePct)
            assertEquals("2.5000", fetched.toleranceAbs)

            val listed = runBlocking { service().list(includeInactive = true, search = null) }.items.single { it.id == id }
            assertEquals("850.0000", listed.expectedAmount)
            assertEquals("5.0000", listed.tolerancePct)
            assertEquals("2.5000", listed.toleranceAbs)
        }
    }

    @Test
    fun `a fifth decimal rounds half up on store`() {
        testDbApp(setupData = { db ->
            bind(db)
            db.seed.shop()
        }) { _, _ ->
            val id = runBlocking { service().create(request(tolerancePct = "5.12345", toleranceAbs = "0.00005")) }.id

            val fetched = runBlocking { service().get(id) }
            assertEquals("5.1235", fetched.tolerancePct)
            assertEquals("0.0001", fetched.toleranceAbs)
        }
    }

    @Test
    fun `the create and update responses`() {
        testDbApp(setupData = { db ->
            bind(db)
            db.seed.shop()
        }) { _, _ ->
            val created = runBlocking { service().create(request(expectedAmount = "850")) }
            assertEquals("850.0000", created.expectedAmount, "create echoes the stored scale (850.0000 today)")

            val updated = runBlocking { service().update(created.id, updateOf("1400")) }
            // Was 1400 before slice 3 (the entity kept the parsed value in the identity map; no re-read).
            // Decision 3 of slice 3: the response renders the re-read stored row, 1400.0000.
            assertEquals("1400.0000", updated.expectedAmount, "update echoes the stored scale")
        }
    }
}
