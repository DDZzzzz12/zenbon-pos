package org.example.project.features.fiscalgolden

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.toInstant
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.infrastructure.errors.PosException
import kotlin.time.ExperimentalTime

/**
 * The TSE of the fiscal golden scenario: it records every signing call in order and answers
 * deterministically.
 *
 * [mode] is what [getCachedMode] answers: `"SIMULATION"` sends the signer down its one-shot
 * `quickSign` path, `"NORMAL"` (what `LocalTseSignProvider.getCachedMode()` returns for a production
 * TSE, `TseMode.NORMAL.name`) down start → finish.
 *
 * Every number comes from one counter starting at 1001. A `quickSign` draws one value and answers it
 * as both TANR and signature counter. A `startTransaction` draws the TANR; each `updateTransaction`
 * and the `finishTransaction` draw the signature counter they answer, for the TANR they were given.
 * The serial is `"AA".repeat(32)`, the signature `"U0lH"`, and every timestamp is the [GoldenClock]'s
 * time in Europe/Berlin as epoch seconds. While [up] is false the signing methods throw the
 * unreachable `PosException` that `RealTseTransactionServiceImpl` raises for an unplugged device
 * (`TSE_UNREACHABLE`, 503, "TSE Server is unavailable"); the call is still recorded. Health and
 * connection queries answer like the `SaleSigningCharacterisationTest` device and are not recorded,
 * because pollers make them at times no test controls.
 */
class RecordingTseDevice(
    private val clock: GoldenClock,
    private val mode: String,
) : TseSignProvider {
    /**
     * One recorded signing call; [processType] and [processData] are empty where the call has none.
     * [tanr] is the TANR the call issued (start, quickSign) or addressed (update, finish); null for an
     * issuing call made while the device was down.
     */
    data class DeviceCall(
        val seq: Int,
        val method: String,
        val clientId: String,
        val processType: String,
        val processData: String,
        val tanr: Long?,
    )

    @Volatile var up = true

    private val calls = mutableListOf<DeviceCall>()
    private val issued = mutableListOf<Pair<Long, String>>()
    private val signatureCounters = mutableMapOf<Long, Long>()
    private val openTypes = mutableMapOf<Long, String>()
    private var counter = 1000L

    /** Every recorded call, in call order. */
    @Synchronized
    fun calls(): List<DeviceCall> = calls.toList()

    /** Every TANR this device handed out, in the order it handed them out. */
    @Synchronized
    fun tanrs(): List<Long> = issued.map { it.first }

    /** The client a TANR was issued to. */
    @Synchronized
    fun clientOf(tanr: Long): String = issued.first { it.first == tanr }.second

    /** The last signature counter answered for [tanr]; the TANR itself while nothing was signed under it. */
    @Synchronized
    fun signatureCounterOf(tanr: Long): Long = signatureCounters[tanr] ?: tanr

    /**
     * Golden (c): one line per call, `#<seq> <method> client=<id> type=<type> tanr=<n> data=<escaped data>`.
     * `tanr` is the TANR a start or quickSign handed out, or the one an update or finish was asked to
     * address; `-` for a start or quickSign made while the device was down.
     */
    fun log(): String =
        calls().joinToString("") { call ->
            "#${call.seq} ${call.method} client=${call.clientId} type=${call.processType} tanr=${call.tanr ?: "-"} " +
                "data=${escape(call.processData)}\n"
        }

    override suspend fun quickSign(
        processType: String,
        processData: String,
        clientId: String,
    ): TseDto.SignResultDto {
        val tanr = call("quickSign", clientId, processType, processData) { issue(clientId).also { signatureCounters[it] = it } }
        return signed(processType, tanr, tanr)
    }

    override suspend fun startTransaction(
        processType: String,
        clientId: String,
    ): TseDto.TransactionStartResultDto {
        val tanr = call("startTransaction", clientId, processType, "") { issue(clientId).also { openTypes[it] = processType } }
        return TseDto.TransactionStartResultDto(
            success = true,
            processType = processType,
            transactionNumber = tanr,
            timestamp = epochSeconds(),
            clientId = clientId,
            serialNumber = SERIAL,
        )
    }

    override suspend fun updateTransaction(
        transactionNumber: Long,
        processData: String,
        clientId: String,
    ): TseDto.SignResultDto {
        val processType = synchronized(this) { openTypes[transactionNumber].orEmpty() }
        var signatureCounter = 0L
        call("updateTransaction", clientId, processType, processData, addressed = transactionNumber) {
            signatureCounter = sign(transactionNumber)
            transactionNumber
        }
        return signed(processType, transactionNumber, signatureCounter)
    }

    override suspend fun finishTransaction(
        transactionNumber: Long,
        processData: String,
        clientId: String,
        processType: String,
    ): TseDto.SignResultDto {
        var signatureCounter = 0L
        call("finishTransaction", clientId, processType, processData, addressed = transactionNumber) {
            openTypes.remove(transactionNumber)
            signatureCounter = sign(transactionNumber)
            transactionNumber
        }
        return signed(processType, transactionNumber, signatureCounter)
    }

    override suspend fun checkHealth(): TseDto.HealthCheckResultDto =
        TseDto.HealthCheckResultDto(
            healthy = up,
            initialized = up,
            validTime = up,
            passedSelfTest = up,
            remainingSignatures = 1_000L,
            availableCapacity = 1_000L,
        )

    override fun isConnected(): Boolean = up

    override fun getCachedMode(): String = mode

    override fun registerConnectionListener() = Unit

    override suspend fun restartConnection(): TseDto.HealthCheckResultDto = checkHealth()

    override fun close() = Unit

    /**
     * Records one call. While the device is up, [answer] runs under the device's lock and yields the
     * TANR of the call; while it is down the call is recorded with the TANR it [addressed] (null for
     * a call that would have issued one) and fails.
     */
    private fun call(
        method: String,
        clientId: String,
        processType: String,
        processData: String,
        addressed: Long? = null,
        answer: () -> Long,
    ): Long {
        val reachable = up
        synchronized(this) {
            val tanr = if (reachable) answer() else addressed
            calls += DeviceCall(calls.size + 1, method, clientId, processType, processData, tanr)
            if (reachable) return checkNotNull(tanr) { "$method answered no TANR" }
        }
        throw PosException(PosErrorCode.TSE_UNREACHABLE, HttpStatusCode.ServiceUnavailable, "TSE Server is unavailable")
    }

    /** Draws a new TANR for [clientId]; call under the device's lock. */
    private fun issue(clientId: String): Long {
        counter += 1
        issued += counter to clientId
        return counter
    }

    /** Draws the signature counter of a signature under [tanr]; call under the device's lock. */
    private fun sign(tanr: Long): Long {
        counter += 1
        signatureCounters[tanr] = counter
        return counter
    }

    private fun signed(
        processType: String,
        tanr: Long,
        signatureCounter: Long,
    ): TseDto.SignResultDto {
        val time = epochSeconds()
        return TseDto.SignResultDto(
            success = true,
            processType = processType,
            transactionNumber = tanr,
            signature = "U0lH",
            timestamp = time,
            serialNumber = SERIAL,
            signatureCounter = signatureCounter,
            signatureAlgorithm = "ecdsa-plain-SHA384",
            startTimestamp = time,
        )
    }

    @OptIn(ExperimentalTime::class)
    private fun epochSeconds(): Long = clock.now.toInstant(clock.getTimeZone()).epochSeconds

    private fun escape(data: String): String = data.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n")

    private companion object {
        val SERIAL = "AA".repeat(32)
    }
}
