package org.example.project.db.archive

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ManifestTallyTest {
    private val table =
        ArchiveTable(
            name = "bill",
            columns =
                listOf(
                    ArchiveColumn("id", ColumnFamily.INTEGER),
                    ArchiveColumn("amount", ColumnFamily.DECIMAL, 4),
                    ArchiveColumn("tip", ColumnFamily.DECIMAL, 2),
                    ArchiveColumn("note", ColumnFamily.TEXT),
                ),
            primaryKey = listOf("id"),
        )

    @Test
    fun `counts rows and sums decimals exactly, NULL adding nothing`() {
        val csv = "id,amount,note\n1,1.10,a\n2,,b\n3,2.205,\"\"\n"
        assertEquals(
            TableManifest(rows = 3, totals = mapOf("amount" to "3.3050", "tip" to "0.00")),
            ManifestTally.of(table, csv.iterator()),
        )
    }

    @Test
    fun `an empty CSV tallies to zero`() {
        assertEquals(TableManifest(0, mapOf("amount" to "0.0000", "tip" to "0.00")), ManifestTally.of(table, "".iterator()))
    }
}
