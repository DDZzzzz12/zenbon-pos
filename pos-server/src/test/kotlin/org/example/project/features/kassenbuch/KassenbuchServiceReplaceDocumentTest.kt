package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@DisplayName("KassenbuchServiceImpl.replaceDocument")
@Tag("testdb")
class KassenbuchServiceReplaceDocumentTest {
    private lateinit var db: TestDbScope

    private lateinit var service: KassenbuchServiceImpl
    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()

        // Proxy out the unused collaborators — replaceDocument only touches the records and the document port.
        service =
            db.seed.kassenbuchServiceOf(
                terminalRepository = noopProxy(),
                documents = db.seed.kassenbuchDocuments(pdfGenerationService = noopProxy(), documentManagementService = noopProxy()),
                configManager = noopProxy(),
                signer =
                    db.seed.kassenbuchTseSigner(
                        noopProxy(),
                        org.example.project.features.tse.domain.factory.TseServiceFactory(
                            tseSignClient = noopProxy(),
                            signer = db.seed.tseVorgangSigner(noopProxy(), noopProxy(), noopProxy()),
                        ),
                        noopProxy(),
                    ),
            )

        shop = db.seed.shop()
        employee = db.seed.admin()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private inline fun <reified T : Any> noopProxy(): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, _ ->
            // The money DTOs now carry the shop currency, so mappers resolve it on these paths.
            if (method.name == "getDefaultCurrency") return@newProxyInstance "EUR"
            throw NotImplementedError("Stub: ${T::class.simpleName}.${method.name} should not be called in replaceDocument tests")
        } as T
    }

    private fun createHeader(
        isLocked: Boolean = false,
        linked: DocumentRecord? = null,
    ): Long =
        run {
            db.fiscalRows.kassenbuchHeader(
                shopId = shop.shopId,
                cashBookId = db.seed.fiscalBook(shop.shopId).id,
                employeeId = employee.id,
                entryType = KassenbuchEntryType.CASH_SALE,
                belegNr = "2026-04-0001",
                belegDatum = "13.04.2026",
                belegtext = "Test entry",
                waehrung = "EUR",
                totalAmount = BigDecimal("10.0000"),
                currentBalance = BigDecimal("10.0000"),
                tseSigningStatus = TseSigningStatus.SIGNED,
                linkedDocumentId = linked?.id,
                isLocked = isLocked,
                createdAt = currentTimeStamp(),
            )
        }

    private var docCounter = 0

    private fun createDocument(filename: String = "doc-${++docCounter}.pdf"): DocumentRecord =
        run {
            ClosingDocuments(db.seed).create(
                filename = filename,
                fileType = "INVOICE",
                filePath = "/tmp/test/$filename",
                fileSize = 1024L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = employee.id,
                contentHash = "hash-$filename",
                mediaType = "application/pdf",
            )
        }

    @Test
    fun `replaceDocument swaps linked document and keeps old document row`() =
        runBlocking {
            val oldDoc = createDocument("old.pdf")
            val newDoc = createDocument("new.pdf")
            val header = createHeader(linked = oldDoc)

            val detail =
                service.replaceDocument(
                    employee.id.toString(),
                    "test-device",
                    header,
                    newDoc.id,
                )

            assertEquals(header, detail.headerId)

            run {
                val reloaded = db.seed.header(header)
                assertNotNull(reloaded)
                assertEquals(newDoc.id, reloaded.linkedDocumentId)

                val oldReloaded = ClosingDocuments(db.seed).find(oldDoc.id)
                assertNotNull(oldReloaded, "Old document row must still exist after replace")
                assertEquals(oldDoc.id, oldReloaded.id)
            }
        }

    @Test
    fun `replaceDocument rejects when header is locked`() =
        runBlocking {
            val oldDoc = createDocument("old.pdf")
            val newDoc = createDocument("new.pdf")
            val header = createHeader(isLocked = true, linked = oldDoc)

            val ex =
                runCatching {
                    service.replaceDocument(
                        employee.id.toString(),
                        "test-device",
                        header,
                        newDoc.id,
                    )
                }.exceptionOrNull()
            assertNotNull(ex, "Expected PosException but call succeeded")
            assertTrue(ex is PosException, "Expected PosException, got ${ex::class.simpleName}")
            assertEquals(PosErrorCode.VALIDATION_FAILED, ex.code)

            // Header is unchanged
            run {
                val reloaded = db.seed.header(header)
                assertNotNull(reloaded)
                assertEquals(oldDoc.id, reloaded.linkedDocumentId)
            }
        }

    @Test
    fun `replaceDocument returns NOT_FOUND for unknown header`() =
        runBlocking {
            val newDoc = createDocument("new.pdf")

            val ex =
                runCatching {
                    service.replaceDocument(
                        employee.id.toString(),
                        "test-device",
                        999999L,
                        newDoc.id,
                    )
                }.exceptionOrNull()
            assertNotNull(ex, "Expected PosException but call succeeded")
            assertTrue(ex is PosException, "Expected PosException, got ${ex::class.simpleName}")
            assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, ex.code)
        }

    @Test
    fun `replaceDocument rejects when new document is already linked to a different header`() =
        runBlocking {
            val docA = createDocument("a.pdf")
            val docB = createDocument("b.pdf")
            val headerA = createHeader(linked = docA)
            val headerB =
                run {
                    db.fiscalRows.kassenbuchHeader(
                        shopId = shop.shopId,
                        cashBookId = db.seed.fiscalBook(shop.shopId).id,
                        employeeId = employee.id,
                        entryType = KassenbuchEntryType.CASH_SALE,
                        belegNr = "2026-04-0002",
                        belegDatum = "13.04.2026",
                        belegtext = "Second entry",
                        waehrung = "EUR",
                        totalAmount = BigDecimal("10.0000"),
                        currentBalance = BigDecimal("10.0000"),
                        tseSigningStatus = TseSigningStatus.SIGNED,
                        linkedDocumentId = docB.id,
                        isLocked = false,
                        createdAt = currentTimeStamp(),
                    )
                }

            val ex =
                runCatching {
                    service.replaceDocument(
                        employee.id.toString(),
                        "test-device",
                        headerA,
                        docB.id,
                    )
                }.exceptionOrNull()
            assertNotNull(ex, "Expected PosException but call succeeded")
            assertTrue(ex is PosException, "Expected PosException, got ${ex::class.simpleName}")
            assertEquals(PosErrorCode.VALIDATION_FAILED, ex.code)

            run {
                assertEquals(
                    docA.id,
                    db.seed
                        .header(headerA)
                        ?.linkedDocumentId,
                )
                assertEquals(
                    docB.id,
                    db.seed
                        .header(headerB)
                        ?.linkedDocumentId,
                )
            }
        }

    @Test
    fun `replaceDocument returns NOT_FOUND for unknown document`() =
        runBlocking {
            val oldDoc = createDocument("old.pdf")
            val header = createHeader(linked = oldDoc)

            val ex =
                runCatching {
                    service.replaceDocument(
                        employee.id.toString(),
                        "test-device",
                        header,
                        999999L,
                    )
                }.exceptionOrNull()
            assertNotNull(ex, "Expected PosException but call succeeded")
            assertTrue(ex is PosException, "Expected PosException, got ${ex::class.simpleName}")
            assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, ex.code)
        }
}
