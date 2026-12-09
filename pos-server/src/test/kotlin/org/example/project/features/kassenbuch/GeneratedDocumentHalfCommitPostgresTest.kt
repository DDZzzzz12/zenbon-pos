package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.data.service.PdfGenerationServiceImpl
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.setup.domain.service.ShopInfoService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The PostgreSQL half of `GeneratedDocumentHalfCommitTest`. On PostgreSQL a failed statement aborts the
 * transaction it ran in, so a closing whose report insert fails cannot carry on: its next write fails
 * too, and the closing rolls back whole. That is what the Z-Bon path did before the document service moved to
 * records, and it is atomic. (The H2 twin, which pinned that H2 instead carries on after the failed statement, went
 * with H2 in step 5: TestDb is PostgreSQL.)
 *
 * The PDF service and the documents port are wired as `ReposModule`/`ServicesModule` wire them, on the class's own
 * TestDb engine; only the documents repository collides ([CollidingDocumentRecordRepository]).
 * A Z-Bon report never asks the shop service anything, so that collaborator refuses every call.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("A failing Z-Bon report insert does not half-commit the closing (PostgreSQL)")
class GeneratedDocumentHalfCommitPostgresTest {
    private lateinit var db: TestDbScope
    private lateinit var root: File
    private lateinit var documents: KassenbuchDocuments
    private lateinit var employeeId: UUID

    @BeforeAll
    fun startDatabase() {
        db = TestDbScope.open()
        db.seed.shop()
        employeeId = db.seed.admin().id
        root = Files.createTempDirectory("half-commit-pg").toFile()

        val engine = db.engine
        val records = DocumentRecordRepositoryImpl(engine, ::currentTimeStamp)
        val storage =
            object : IShopConfigurationManager by ShopConfigurationManager {
                override suspend fun getDocumentStoragePath(): String = root.absolutePath
            }
        val pdf =
            PdfGenerationServiceImpl(
                documents = CollidingDocumentRecordRepository(records),
                shopInfoService = refusingShopInfoService(),
                configManager = storage,
            )
        documents = db.seed.kassenbuchDocuments(pdfGenerationService = pdf)
    }

    @AfterAll
    fun stopDatabase() {
        root.deleteRecursively()
        db.close()
    }

    @Test
    fun `a closing whose report insert fails rolls back whole`() {
        runCatching { runBlocking { ZBonClosingFixture.closing(db, documents, employeeId, "HC-PG") } }

        val outcome = ZBonClosingFixture.outcome(db, "HC-PG")
        assertEquals(outcome.before, outcome.after, "never one half of the closing without the other: $outcome")
        assertEquals(ZBonClosingFixture.Outcome(before = false, after = false, beforeLinkedDocumentId = null), outcome)
    }

    private fun refusingShopInfoService(): ShopInfoService =
        Proxy.newProxyInstance(ShopInfoService::class.java.classLoader, arrayOf(ShopInfoService::class.java)) { _, method, _ ->
            throw UnsupportedOperationException("a Z-Bon report does not ask the shop service (${method.name})")
        } as ShopInfoService
}
