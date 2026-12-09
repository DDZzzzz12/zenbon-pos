package org.example.project.features.fiscalgolden

import io.ktor.http.HttpStatusCode
import org.example.project.core.error.PosErrorCode
import org.example.project.infrastructure.errors.PosException

/** One armed failure of a [FaultingTseDevice] call. */
sealed interface Fault {
    /** The device refuses the call: it throws [code] without reaching the delegate, so nothing is signed. */
    data class Refuse(
        val code: PosErrorCode,
    ) : Fault

    /** The device does the work (the delegate is called), then the reply is lost: it throws [code]. */
    data class LoseReply(
        val code: PosErrorCode,
    ) : Fault

    /** The device does the work, then answers for a TANR one higher than the one it was asked about. */
    data object AnswerForeign : Fault

    companion object {
        /**
         * The exception a fault with [code] throws: 503 with the code's name as its message, except
         * `TSE_TRANSACTION_NOT_OPEN`, which is a 409 as `TseVorgangSigner.notOpen` raises it.
         */
        fun exceptionOf(code: PosErrorCode): PosException {
            val status = if (code == PosErrorCode.TSE_TRANSACTION_NOT_OPEN) HttpStatusCode.Conflict else HttpStatusCode.ServiceUnavailable
            return PosException(code, status, code.name)
        }
    }
}
