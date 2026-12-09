package org.example.project.db.archive

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ArchiveCatalogTsvTest {
    @Test
    fun `print then parse is the identity`() {
        val text =
            "bill\tid\tINTEGER\t\t1\n" +
                "bill\ttotal\tDECIMAL\t4\t\n" +
                "bill\tclosed\tBOOLEAN\t\t\n" +
                "item_link\titem_id\tINTEGER\t\t2\n" +
                "item_link\tlink_id\tINTEGER\t\t1\n"
        val catalog = ArchiveCatalogTsv.parse("# comment\n$text")
        assertEquals(listOf("link_id", "item_id"), catalog.table("item_link")!!.primaryKey)
        assertEquals(text, ArchiveCatalogTsv.print(catalog))
        assertEquals(catalog.tables, ArchiveCatalogTsv.parse(ArchiveCatalogTsv.print(catalog)).tables)
    }
}
