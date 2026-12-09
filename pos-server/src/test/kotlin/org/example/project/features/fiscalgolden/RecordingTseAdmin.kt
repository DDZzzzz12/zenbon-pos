package org.example.project.features.fiscalgolden

import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.testutils.TseTarFixture
import java.io.File
import java.lang.reflect.Proxy

/**
 * The TSE admin side of the fiscal golden scenario. Only [exportFull] is live: it writes a TAR of one
 * FinishTransaction log message per TANR [device] handed out (serial byte `0xAA`, counter = the
 * signature counter the device answered for it, which is the TANR itself for a `quickSign`, client =
 * the client the TANR was issued to) into [dir] and keeps the bytes in [lastTar]. Every
 * other method fails, so an unexpected admin call shows up instead of answering something made up.
 */
class RecordingTseAdmin(
    private val device: RecordingTseDevice,
    private val dir: File,
) : TseAdminProvider by unused() {
    /** The TAR bytes the last [exportFull] handed out; null before the first export. */
    @Volatile var lastTar: ByteArray? = null
        private set

    /** The file name the last [exportFull] answered with; null before the first export. */
    @Volatile var lastFileName: String? = null
        private set

    /** How often [exportFull] ran; the file name alone cannot tell a second export from the first (it is fixed). */
    @Volatile var exports: Int = 0
        private set

    override suspend fun exportFull(outputPath: String): TseDto.ExportResultDto {
        exports++
        val tar =
            TseTarFixture.tar(
                device.tanrs().map { TseTarFixture.logMessage(0xAA, it, counter = device.signatureCounterOf(it), client = device.clientOf(it)) },
            )
        dir.mkdirs()
        val file = File(dir, "tse-export.tar").apply { writeBytes(tar) }
        lastTar = tar
        lastFileName = file.name
        return TseDto.ExportResultDto(
            success = true,
            exportType = "FULL",
            filePath = file.absolutePath,
            fileName = file.name,
            fileSize = tar.size.toLong(),
            bytesExported = tar.size.toLong(),
        )
    }

    private companion object {
        fun unused(): TseAdminProvider =
            Proxy.newProxyInstance(
                TseAdminProvider::class.java.classLoader,
                arrayOf(TseAdminProvider::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "toString" -> "RecordingTseAdmin"
                    "hashCode" -> 0
                    "equals" -> false
                    else -> throw NotImplementedError("TseAdminProvider.${method.name} is not used by the fiscal golden scenario")
                }
            } as TseAdminProvider
    }
}

/** The admin provider of the fiscal golden scenario, exporting what [device] signed into [dir]. */
fun recordingTseAdmin(
    device: RecordingTseDevice,
    dir: File,
): RecordingTseAdmin = RecordingTseAdmin(device, dir)
