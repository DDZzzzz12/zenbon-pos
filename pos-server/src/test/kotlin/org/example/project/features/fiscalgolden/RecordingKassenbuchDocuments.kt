package org.example.project.features.fiscalgolden

import org.example.project.core.domain.dto.document.DocumentSummaryDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.RenderedDocument
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.koin.core.module.Module
import org.koin.dsl.module
import java.util.UUID

/**
 * The production [KassenbuchDocuments] ([delegate]) that records the arguments of every recorded
 * Eigenbeleg, in record order, and passes every call through unchanged: what the
 * `eigenbelege.txt` goldens pin as the Eigenbeleg's content. The rendered PDF's bytes are not
 * recorded (PDFBox stamps them with the wall clock); the stored row is pinned by the `documents` dump.
 *
 * Every writer renders and records separately (`renderEigenbeleg`, then `recordEigenbeleg`); its one line is written
 * when its record returns: the rendered content's arguments and the recorded document id. A render that throws ends
 * its line `-> threw <class>` at once; a record that throws ends the rendered content's line the same way.
 */
class RecordingKassenbuchDocuments : KassenbuchDocuments {
    lateinit var delegate: KassenbuchDocuments

    private val lines = mutableListOf<String>()

    /**
     * One line per call: `#<n> belegNr=… date=… type=… amount=… description=… employee=…
     * correctsBelegNr=… correctsDate=… reason=… -> document=<id>`, null as `∅`, CR/LF and backslash
     * escaped; a call that threw ends `-> threw <class>`.
     */
    @Synchronized
    fun log(): String = lines.joinToString("") { "$it\n" }

    /** Passed through; its line is written by [recordEigenbeleg] (or here, when the render throws). */
    override suspend fun renderEigenbeleg(content: EigenbelegContent): RenderedEigenbeleg =
        try {
            delegate.renderEigenbeleg(content)
        } catch (e: Exception) {
            record("${callOf(content)} -> threw ${e::class.simpleName}")
            throw e
        }

    /** Writes the line of the rendered content with the recorded document id. */
    override fun recordEigenbeleg(rendered: RenderedEigenbeleg): Long {
        val call = callOf(rendered.content)
        val id =
            try {
                delegate.recordEigenbeleg(rendered)
            } catch (e: Exception) {
                record("$call -> threw ${e::class.simpleName}")
                throw e
            }
        record("$call -> document=$id")
        return id
    }

    override suspend fun renderZBonReport(zBon: ZBonDto.ZBonResponseDto): RenderedDocument = delegate.renderZBonReport(zBon)

    override fun recordZBonReport(
        rendered: RenderedDocument,
        employeeId: UUID,
        kassenbuchHeaderId: Long?,
    ): Long = delegate.recordZBonReport(rendered, employeeId, kassenbuchHeaderId)

    override suspend fun copyDocument(
        sourceDocumentId: Long,
        copiedBy: UUID,
    ): Long = delegate.copyDocument(sourceDocumentId, copiedBy)

    override suspend fun documentBytes(documentId: Long): ByteArray = delegate.documentBytes(documentId)

    override fun documentExists(documentId: Long): Boolean = delegate.documentExists(documentId)

    override fun linkedDocumentOf(documentId: Long?): DocumentSummaryDto? = delegate.linkedDocumentOf(documentId)

    override fun storedZBonReportId(linkedDocumentIds: List<Long>): Long? = delegate.storedZBonReportId(linkedDocumentIds)

    override fun zBonReportPdf(zBon: ZBonDto.ZBonResponseDto): ByteArray = delegate.zBonReportPdf(zBon)

    override fun kassenmeldungPdf(data: ShopConfigurationDto.KassenMeldungResponseDto): ByteArray = delegate.kassenmeldungPdf(data)

    /** The Koin override that installs this recorder over the production implementation. */
    fun koinModule(): Module {
        val recorder = this
        return module {
            single<KassenbuchDocuments> {
                recorder.delegate = KassenbuchDocumentsImpl(get(), get(), get(), get())
                recorder
            }
        }
    }

    /** The arguments part of one line. */
    private fun callOf(content: EigenbelegContent): String =
        listOf(
            "belegNr" to content.belegNr,
            "date" to content.date,
            "type" to content.entryType,
            "amount" to content.amount,
            "description" to content.description,
            "employee" to content.employeeId.toString(),
            "correctsBelegNr" to content.correctsBelegNr,
            "correctsDate" to content.correctsDate,
            "reason" to content.reason,
        ).joinToString(" ") { (key, value) -> "$key=${value?.let(::escape) ?: "∅"}" }

    @Synchronized
    private fun record(line: String) {
        lines += "#${lines.size + 1} $line"
    }

    private fun escape(value: String): String = value.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n")
}
