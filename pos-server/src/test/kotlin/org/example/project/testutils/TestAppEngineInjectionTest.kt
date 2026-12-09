package org.example.project.testutils

import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * `testApp(engine = …)` binds the given engine for the whole app graph: Koin's [DatabaseEngine] and [Transactor] are the
 * TestDb handle's, and a repository taken from Koin writes into the TestDb database. `DatabaseFactory` adopts that engine, so
 * `initDB()` inside `module()` does not boot a database of its own.
 */
@Tag("testdb")
@DisplayName("testApp runs the app's repositories on an injected engine")
class TestAppEngineInjectionTest {
    private lateinit var db: TestDbHandle

    @BeforeEach
    fun setUp() {
        db = TestDb.newDatabase()
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    @Test
    fun `the app graph runs on the injected engine`() {
        var categoriesInTestDb = -1
        testApp(engine = { db.engine }) { _ ->
            val koin = GlobalContext.get()
            assertSame(db.engine, koin.get<DatabaseEngine>())
            assertSame(db.engine.transactor, koin.get<Transactor>())

            val categories = koin.get<ProductCategoryRepository>()
            koin.get<Transactor>().run(write = true) {
                categories.create(ProductCategoryDraft(null, "Injected", null, null, null, true, null, "ALL"))
            }
            categoriesInTestDb =
                db.dataSource.connection.use { conn ->
                    conn.createStatement().executeQuery("SELECT count(*) FROM product_category WHERE name = 'Injected'").use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }
        assertEquals(1, categoriesInTestDb, "the category must land in the TestDb database")
    }
}
