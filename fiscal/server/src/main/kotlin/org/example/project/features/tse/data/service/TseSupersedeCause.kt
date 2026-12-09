package org.example.project.features.tse.data.service

/**
 * Why [TseVorgangSigner] superseded a STARTED TANR instead of finishing it. Each cause has its own register text
 * (`tse_explanation`, category SUPERSEDED): the text is evidence for an auditor reading the TSE export beside our
 * records, so it must say what actually happened to that number (follow-up 6(a)). The text names no serial; the
 * explanation row carries the serial of the TSE that opened the TANR.
 */
enum class TseSupersedeCause {
    /** The device reported the TANR as no longer open: it closed it without the till receiving the finish. */
    NOT_OPEN,

    /** A resumed TANR, and nothing has identified the attached TSE since the restart (or the row names no TSE). */
    DEVICE_UNIDENTIFIED,

    /** A resumed TANR that a different TSE than the attached one opened. */
    OTHER_DEVICE,

    /** The finish was answered for another TANR or by another TSE; the answer was not stored. */
    FOREIGN_ANSWER,

    /** The TSE was switched to SIMULATION mode before the TANR was finished; the Vorgang was quick-signed. */
    SIMULATION,
    ;

    /** The register text for the superseded [tanr]. */
    fun explanationText(tanr: Long): String =
        when (this) {
            NOT_OPEN ->
                "TSE-Transaktion $tanr abgeschlossen, Antwort nicht erhalten; $RESIGNED"
            DEVICE_UNIDENTIFIED ->
                "TSE-Transaktion $tanr von der Kasse nicht abgeschlossen: Nach einem Neustart war das angeschlossene " +
                    "TSE noch nicht als das Gerät erkannt, das die Transaktion gestartet hat; $RESIGNED"
            OTHER_DEVICE ->
                "TSE-Transaktion $tanr von der Kasse nicht abgeschlossen: Sie wurde auf einem anderen TSE gestartet " +
                    "als dem jetzt angeschlossenen; der Vorgang wurde auf dem angeschlossenen TSE unter neuer TANR " +
                    "signiert (BSI TR-03153-1 §9.4)."
            FOREIGN_ANSWER ->
                "TSE-Transaktion $tanr: Das TSE beantwortete den Abschluss für eine andere Transaktion oder von " +
                    "einem anderen TSE aus; die Antwort wurde nicht übernommen; $RESIGNED"
            SIMULATION ->
                "TSE-Transaktion $tanr von der Kasse nicht abgeschlossen: Das TSE wurde vor dem Abschluss in den " +
                    "Simulationsmodus geschaltet; der Vorgang wurde im Simulationsmodus ohne gültige TSE-Signatur erfasst."
        }

    private companion object {
        const val RESIGNED = "der Vorgang wurde unter neuer TANR signiert (BSI TR-03153-1 §9.4)."
    }
}
