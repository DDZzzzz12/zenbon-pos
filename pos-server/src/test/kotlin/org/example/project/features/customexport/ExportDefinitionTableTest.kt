package org.example.project.features.customexport

import org.example.project.features.customexport.domain.models.ExportDefinitionFieldRecord
import org.example.project.features.customexport.domain.models.NewExportDefinition
import org.example.project.features.customexport.domain.repository.ExportDefinitionRepository
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The saved export: a subject, its chosen columns, and the order they come out in, on the fresh-install schema (TestDb). */
@Tag("testdb")
@DisplayName("Export definition tables")
class ExportDefinitionTableTest {
    private fun newDefinition(
        shopId: Long,
        name: String,
        fields: List<ExportDefinitionFieldRecord>,
        createdBy: String? = null,
    ) = NewExportDefinition(
        shopId = shopId,
        name = name,
        subjectKey = "business_partner",
        createdByEmployeeId = createdBy,
        dateFrom = null,
        dateTo = null,
        enabledToggles = null,
        fields = fields,
    )

    @Test
    fun `a definition round-trips with its fields in position order`() {
        exportTest { shop ->
            val definitions = seed.repository<ExportDefinitionRepository>()
            val definitionId =
                seed.write {
                    // Inserted out of order on purpose: if the read below happened to return
                    // insertion order, that would prove nothing about `position`.
                    definitions
                        .create(
                            newDefinition(
                                shop,
                                "Kreditoren mit USt-IdNr.",
                                listOf(
                                    ExportDefinitionFieldRecord("city", 2, "Ort"),
                                    ExportDefinitionFieldRecord("name", 0, "Firma"),
                                    ExportDefinitionFieldRecord("vat_id", 1, "USt-IdNr."),
                                ),
                                createdBy = "admin",
                            ),
                        ).id
                }

            seed.write {
                val definition = definitions.findById(definitionId)
                assertNotNull(definition, "the definition survives the transaction it was written in")
                assertEquals("Kreditoren mit USt-IdNr.", definition.name)
                assertEquals("business_partner", definition.subjectKey)
                assertNull(definition.dateFrom, "an unbounded definition stores no lower bound")
                assertNull(definition.enabledToggles, "no toggle was switched on")
                assertEquals(listOf("Firma", "USt-IdNr.", "Ort"), definition.fields.map { it.heading })
            }
        }
    }

    @Test
    fun `deleting a definition deletes its fields`() {
        exportTest { shop ->
            val definitions = seed.repository<ExportDefinitionRepository>()
            val definitionId =
                seed.write {
                    definitions.create(newDefinition(shop, "Wird gelöscht", listOf(ExportDefinitionFieldRecord("name", 0, "Firma")))).id
                }

            seed.write { assertTrue(definitions.delete(definitionId)) }

            seed.write {
                assertNull(definitions.findById(definitionId))
                val orphans = sql.long("SELECT count(*) FROM export_definition_field WHERE definition_id = ?", definitionId)
                assertEquals(0L, orphans, "the child rows cascade with the definition they belong to")
            }
        }
    }

    @Test
    fun `createdAt is set on insert`() {
        exportTest { shop ->
            val definitions = seed.repository<ExportDefinitionRepository>()
            val definitionId = seed.write { definitions.create(newDefinition(shop, "Mit Zeitstempel", emptyList())).id }

            seed.write {
                val definition = assertNotNull(definitions.findById(definitionId))
                // Asserting the year is past the epoch is enough to catch an unset column.
                assertTrue(
                    definition.createdAt.year >= 2020,
                    "createdAt is filled per row, not left at a zero value: ${definition.createdAt}",
                )
                assertNull(definition.updatedAt, "a freshly written definition has never been updated")
            }
        }
    }
}
