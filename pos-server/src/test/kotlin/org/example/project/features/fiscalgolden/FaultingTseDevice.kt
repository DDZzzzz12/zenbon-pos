package org.example.project.features.fiscalgolden

import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.features.tse.domain.provider.TseSignProvider

/**
 * The TSE of the resign golden: a [RecordingTseDevice] that a step can make fail exactly once.
 *
 * [arm] queues one [Fault] for the next call of a signing method (`startTransaction`,
 * `finishTransaction`, `quickSign`); faults armed for one method are used in the order they were
 * armed. Every signing call is logged here, with its outcome, whether or not it reached the
 * delegate. [mode] is what [getCachedMode] answers; every other member delegates.
 */
class FaultingTseDevice(
    private val delegate: RecordingTseDevice,
) : TseSignProvider {
    /** What [getCachedMode] answers: `"NORMAL"` signs start → finish, `"SIMULATION"` one-shot. */
    @Volatile var mode: String = "NORMAL"

    private class Call(
        val method: String,
        val clientId: String,
        val processType: String,
        val processData: String,
        val tanr: Long?,
        val outcome: String,
    )

    private val armed = mutableMapOf<String, ArrayDeque<Fault>>()
    private val calls = mutableListOf<Call>()

    /** Queues [fault] for the next call of [method]. */
    @Synchronized
    fun arm(
        method: String,
        fault: Fault,
    ) {
        require(method in SIGNING_METHODS) { "cannot arm $method" }
        armed.getOrPut(method) { ArrayDeque() }.addLast(fault)
    }

    /** Faults armed but not yet used, by method; a step's landmark checks it is empty. */
    @Synchronized
    fun pendingFaults(): Map<String, Int> = armed.filterValues { it.isNotEmpty() }.mapValues { it.value.size }

    /**
     * One line per signing call: `#<seq> <method> client=<id> type=<processType> tanr=<n|-> data=<escaped>
     * outcome=<ok|refused:CODE|lost:CODE|foreign:<returned tanr>>`. `tanr` is the TANR a start or
     * quickSign was handed by the device (`-` when it was refused), or the one a finish was asked to close.
     */
    @Synchronized
    fun log(): String =
        calls
            .mapIndexed { index, call ->
                "#${index + 1} ${call.method} client=${call.clientId} type=${call.processType} tanr=${call.tanr ?: "-"} " +
                    "data=${escape(call.processData)} outcome=${call.outcome}\n"
            }.joinToString("")

    /** The TANRs a finish reached the device for (ok, lost or foreign), one entry per such call. */
    @Synchronized
    fun finishedTanrs(): List<Long> = calls.filter { it.method == "finishTransaction" && !it.outcome.startsWith("refused:") }.mapNotNull { it.tanr }

    override suspend fun quickSign(
        processType: String,
        processData: String,
        clientId: String,
    ): TseDto.SignResultDto =
        faulted(
            "quickSign",
            clientId,
            processType,
            processData,
            addressed = null,
            tanrOf = { it.transactionNumber },
            foreign = { it.copy(transactionNumber = it.transactionNumber + 1) },
        ) { delegate.quickSign(processType, processData, clientId) }

    override suspend fun startTransaction(
        processType: String,
        clientId: String,
    ): TseDto.TransactionStartResultDto =
        faulted(
            "startTransaction",
            clientId,
            processType,
            "",
            addressed = null,
            tanrOf = { it.transactionNumber },
            foreign = { it.copy(transactionNumber = it.transactionNumber + 1) },
        ) { delegate.startTransaction(processType, clientId) }

    override suspend fun updateTransaction(
        transactionNumber: Long,
        processData: String,
        clientId: String,
    ): TseDto.SignResultDto {
        val result = delegate.updateTransaction(transactionNumber, processData, clientId)
        record(Call("updateTransaction", clientId, result.processType, processData, transactionNumber, "ok"))
        return result
    }

    override suspend fun finishTransaction(
        transactionNumber: Long,
        processData: String,
        clientId: String,
        processType: String,
    ): TseDto.SignResultDto =
        faulted(
            "finishTransaction",
            clientId,
            processType,
            processData,
            addressed = transactionNumber,
            tanrOf = { transactionNumber },
            foreign = { it.copy(transactionNumber = it.transactionNumber + 1) },
        ) { delegate.finishTransaction(transactionNumber, processData, clientId, processType) }

    override suspend fun checkHealth(): TseDto.HealthCheckResultDto? = delegate.checkHealth()

    override fun isConnected(): Boolean = delegate.isConnected()

    override fun getCachedMode(): String = mode

    override fun registerConnectionListener() = delegate.registerConnectionListener()

    override suspend fun restartConnection(): TseDto.HealthCheckResultDto? = delegate.restartConnection()

    override fun close() = delegate.close()

    /**
     * Runs one signing call under the fault armed for [method], if any, and logs it. [tanrOf] is the
     * TANR the log names for a reply; [foreign] rewrites a reply for [Fault.AnswerForeign].
     */
    private suspend fun <T> faulted(
        method: String,
        clientId: String,
        processType: String,
        processData: String,
        addressed: Long?,
        tanrOf: (T) -> Long,
        foreign: (T) -> T,
        call: suspend () -> T,
    ): T {
        when (val fault = take(method)) {
            null -> {
                val result = call()
                record(Call(method, clientId, processType, processData, tanrOf(result), "ok"))
                return result
            }
            is Fault.Refuse -> {
                record(Call(method, clientId, processType, processData, addressed, "refused:${fault.code.name}"))
                throw Fault.exceptionOf(fault.code)
            }
            is Fault.LoseReply -> {
                val result = call()
                record(Call(method, clientId, processType, processData, tanrOf(result), "lost:${fault.code.name}"))
                throw Fault.exceptionOf(fault.code)
            }
            Fault.AnswerForeign -> {
                val result = call()
                val answered = foreign(result)
                record(Call(method, clientId, processType, processData, tanrOf(result), "foreign:${answeredTanr(answered)}"))
                return answered
            }
        }
    }

    private fun answeredTanr(reply: Any?): Long =
        when (reply) {
            is TseDto.SignResultDto -> reply.transactionNumber
            is TseDto.TransactionStartResultDto -> reply.transactionNumber
            else -> error("no TANR in $reply")
        }

    @Synchronized
    private fun take(method: String): Fault? = armed[method]?.removeFirstOrNull()

    @Synchronized
    private fun record(call: Call) {
        calls += call
    }

    private fun escape(data: String): String = data.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n")

    private companion object {
        val SIGNING_METHODS = setOf("startTransaction", "finishTransaction", "quickSign")
    }
}
