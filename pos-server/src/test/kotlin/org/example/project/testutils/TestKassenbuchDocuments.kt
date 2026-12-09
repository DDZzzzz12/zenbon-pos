package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import java.lang.reflect.Proxy

/**
 * The production [KassenbuchDocuments] for tests that build the Kassenbuch repository or a fiscal
 * service by hand: the real delegation over [pdfGenerationService] and [documentManagementService],
 * which default to stand-ins failing on any call. The lookups (`documentExists`, `linkedDocumentOf`,
 * `storedZBonReportId`) need neither: they read the record repository (over the engine), so a test
 * that only links documents passes nothing. The Z-Bon report link goes through the record repository over the same
 * engine, as `ReposModule` binds it.
 */
fun testKassenbuchDocuments(
    pdfGenerationService: PdfGenerationService = notUsed(),
    documentManagementService: DocumentManagementService = notUsed(),
): KassenbuchDocuments =
    KassenbuchDocumentsImpl(
        pdfGenerationService,
        documentManagementService,
        testDocumentRecordRepository(),
        KassenbuchRecordRepositoryImpl(DatabaseFactory.engine()),
    )

/**
 * The production [KassenbuchDocumentLinks] over the engine, for fixtures that link a document to an entry they
 * just wrote. Runs on the caller's transaction. The link is an `UPDATE` through the engine: a fixture that holds the
 * entry as an entity must not read `linkedDocumentId` from that entity afterwards in the same transaction.
 */
fun testKassenbuchDocumentLinks(): KassenbuchDocumentLinks =
    KassenbuchDocumentLinks(KassenbuchRecordRepositoryImpl(DatabaseFactory.engine()), testKassenbuchDocuments())

private inline fun <reified T : Any> notUsed(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        when (method.name) {
            "toString" -> "NotUsed${T::class.simpleName}"
            "hashCode" -> 0
            "equals" -> false
            else -> throw NotImplementedError("${T::class.simpleName}.${method.name} is not used by this test")
        }
    } as T
