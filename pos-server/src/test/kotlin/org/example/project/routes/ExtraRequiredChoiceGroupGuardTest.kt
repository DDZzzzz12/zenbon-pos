package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.choiceGroup
import org.example.project.testutils.seed.extra
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An extra a required choice group cannot do without may not stop being offered (QA admin21
 * NOTE-c21): the delete of the ONLY option of an active group with `minSelections = 1` used to be
 * accepted, and the group kept listing the dead option, so every product carrying it became
 * unorderable. The server refuses with 409 `CHOICE_GROUP_OPTION_REQUIRED`; a deleted extra that the
 * group CAN spare leaves the group's option list.
 */
@DisplayName("Extra delete/deactivate vs. required choice groups")
@Tag("testdb")
class ExtraRequiredChoiceGroupGuardTest {
    private var groupId = 0
    private var onlyOption = 0
    private var spareOption = 0

    /** A required group (min 1) whose ONLY offered option is [onlyOption]; [withSpare] adds a second one. */
    private fun seed(
        db: TestDbScope,
        withSpare: Boolean,
        groupActive: Boolean = true,
    ) {
        db.seed.manager()
        onlyOption = db.seed.extra("Klein", price = "1.5000")
        // An inactive extra in the group does not count as an offered option.
        val retired = db.seed.extra("Alt", price = "1.5000", isActive = false)
        val options = mutableListOf(onlyOption to "1.5000", retired to "1.5000")
        if (withSpare) {
            spareOption = db.seed.extra("Groß", price = "1.5000")
            options += spareOption to "1.5000"
        }
        groupId = db.seed.choiceGroup("Größe", minSelections = 1, maxSelections = 1, options = options)
        if (!groupActive) db.seed.rows.update("choice_group", mapOf("is_active" to false), mapOf("id" to groupId))
    }

    private fun extraActive(
        db: TestDbScope,
        id: Int,
    ): Boolean =
        db.sql
            .rows("SELECT is_active FROM product_extras WHERE id = ?", id)
            .single()
            .bool("is_active")

    @Test
    fun `deleting the only option of a required group answers 409 and keeps the extra`() =
        testDbApp(setupData = { db -> seed(db, withSpare = false) }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response = client.delete("/api/product-extras/$onlyOption") { bearerAuth(token) }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.Conflict, response.status, body)
            assertTrue("CHOICE_GROUP_OPTION_REQUIRED" in body, body)
            assertTrue("Größe" in body, "the refusal names the group: $body")
            assertTrue(extraActive(db, onlyOption), "the extra must still be offered")
        }

    @Test
    fun `deactivating the only option of a required group answers 409`() =
        testDbApp(setupData = { db -> seed(db, withSpare = false) }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response =
                client.put("/api/product-extras/$onlyOption") {
                    bearerAuth(token)
                    setBody(TextContent("""{"name":"Klein","price":"1.50","isActive":false}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            assertTrue(extraActive(db, onlyOption))
        }

    @Test
    fun `an extra the group can spare is deleted and leaves the group's option list`() =
        testDbApp(setupData = { db -> seed(db, withSpare = true) }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response = client.delete("/api/product-extras/$onlyOption") { bearerAuth(token) }
            assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
            assertFalse(extraActive(db, onlyOption))

            val group = client.get("/api/choice-groups/$groupId") { bearerAuth(token) }.bodyAsText()
            assertTrue("\"optionId\":$spareOption" in group, group)
            assertFalse("\"optionId\":$onlyOption" in group, "a deleted extra must leave the option list: $group")
            assertFalse("\"name\":\"Alt\"" in group, "an inactive extra is not listed either: $group")
        }

    @Test
    fun `an inactive group does not hold its options hostage`() =
        testDbApp(setupData = { db -> seed(db, withSpare = false, groupActive = false) }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response = client.delete("/api/product-extras/$onlyOption") { bearerAuth(token) }
            assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
            assertFalse(extraActive(db, onlyOption))
        }
}
