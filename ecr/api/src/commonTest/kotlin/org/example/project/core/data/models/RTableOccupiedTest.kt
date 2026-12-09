package org.example.project.core.data.models

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * rt77 MD-05: the back office offered delete on an occupied table and only the server's 409
 * TABLE_HAS_ACTIVE_SESSION stopped it. [RTable.isOccupied] is the client half of that guard.
 */
class RTableOccupiedTest {
    private fun table(status: String) =
        RTable(
            id = 5,
            tableNumber = "T5",
            seats = 4,
            locationTypeId = 1,
            locationTypeName = "Gastraum",
            tableStatus = status,
            currentSessionId = null,
            gridX = null,
            gridY = null,
            rotation = null,
        )

    @Test
    fun only_an_occupied_table_is_occupied() {
        val seen = listOf("FREE", "OCCUPIED", "RESERVED", "UNKNOWN").associateWith { table(it).isOccupied() }

        assertEquals(mapOf("FREE" to false, "OCCUPIED" to true, "RESERVED" to false, "UNKNOWN" to false), seen)
    }
}
