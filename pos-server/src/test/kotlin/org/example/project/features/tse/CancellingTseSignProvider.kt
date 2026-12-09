package org.example.project.features.tse

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.features.tse.domain.provider.TseSignProvider

/**
 * A device that answers [operation] ("start", "finish" or "quickSign") through [device] and then cancels the job
 * that called it: the shape of a request cancelled while the TSE was answering.
 */
class CancellingTseSignProvider(
    private val device: ScriptedTseSignProvider,
    private val operation: String,
) : TseSignProvider by device {
    override suspend fun startTransaction(
        processType: String,
        clientId: String,
    ): TseDto.TransactionStartResultDto = device.startTransaction(processType, clientId).also { cancelCallerAfter("start") }

    override suspend fun finishTransaction(
        transactionNumber: Long,
        processData: String,
        clientId: String,
        processType: String,
    ): TseDto.SignResultDto = device.finishTransaction(transactionNumber, processData, clientId, processType).also { cancelCallerAfter("finish") }

    override suspend fun quickSign(
        processType: String,
        processData: String,
        clientId: String,
    ): TseDto.SignResultDto = device.quickSign(processType, processData, clientId).also { cancelCallerAfter("quickSign") }

    private suspend fun cancelCallerAfter(answered: String) {
        if (answered == operation) currentCoroutineContext().job.cancel()
    }
}
