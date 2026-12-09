package org.example.project.features.dsfinvk.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.error.PosErrorCode
import org.example.project.infrastructure.errors.PosException

/**
 * The PosException factory the DSFinV-K producers and the export service share.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkExportErrors {
    internal fun fileGenerationFailed(
        msg: String,
        cause: Throwable? = null,
    ) = PosException(
        PosErrorCode.INTERNAL_ERROR,
        HttpStatusCode.InternalServerError,
        "DSFinV-K file generation failed: $msg",
        cause = cause,
    )
}
