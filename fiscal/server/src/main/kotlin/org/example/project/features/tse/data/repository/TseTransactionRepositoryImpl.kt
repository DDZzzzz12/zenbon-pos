package org.example.project.features.tse.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.db.DatabaseEngine
import org.example.project.features.tse.domain.models.NewTseTransaction
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionResult
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.fiscal.db.FiscalDatabases
import org.example.project.utils.formatter.TseSerialFormat
import org.slf4j.LoggerFactory

/**
 * [TseTransactionRepository] (and the ecr/accounting read port [org.example.project.features.tse.domain.repository.TseTransactionReader])
 * on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction: every call runs in
 * the caller's.
 */
class TseTransactionRepositoryImpl(
    private val engine: DatabaseEngine,
) : TseTransactionRepository {
    private val logger = LoggerFactory.getLogger(TseTransactionRepositoryImpl::class.java)
    private val queries = FiscalDatabases.create(engine.driver).tseTransactionQueries

    override fun findById(id: Long): TseTransactionRecord? = queries.selectById(id, ::record).executeAsOneOrNull()

    override fun findByIds(ids: Collection<Long>): Map<Long, TseTransactionRecord> =
        ids
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectByIds(chunk, ::record).executeAsList() }
            .associateBy { it.id }

    override fun insert(new: NewTseTransaction): TseTransactionRecord {
        logger.debug("Creating TSE transaction for processType=${new.processType}, txNum=${new.transactionNumber}, mode=${new.tseMode}")
        // TR-03153-1 §9.3.2: the serial identifying the TSE must be the hex string. Done here rather than at each call
        // site so every writer is covered, and written to both columns so a new row needs no fallback (V82).
        val hex = TseSerialFormat.normalizeToHex(new.tseSerialNumber)
        queries.insert(
            tseSerialNumber = hex,
            // A SIMULATION row has no device, so it has no TSE serial to identify: its "SIM-TSE-001" placeholder
            // (Base64, not 32 bytes) used to land in this hex column verbatim (real-TSE QA rt12, finding e). Null
            // instead. The raw column keeps the placeholder, so serialHex() and the month-end simulated-signature
            // check, which both fall back to it, read exactly what they read before.
            tseSerialHex = if (new.tseMode == TseMode.SIMULATION) null else hex,
            transactionNumber = new.transactionNumber,
            processType = new.processType,
            processDataHash = new.processDataHash,
            signature = new.signature,
            startTime = new.startTime,
            clientId = new.clientId,
            tseMode = new.tseMode.name,
            tseStartTimestamp = new.tseStartTimestamp,
            referenceId = new.referenceId,
            entityType = new.entityType,
            state = new.state.name,
            logTimeFormat = new.logTimeFormat,
        )
        val id = engine.sql.lastInsertId()
        val stored = checkNotNull(findById(id)) { "TSE transaction $id not readable right after its insert" }
        logger.info("TSE transaction created: ID=$id, txNum=${new.transactionNumber}")
        return stored
    }

    override fun findCurrentByReference(
        referenceId: String,
        entityType: String,
    ): TseTransactionRecord? = queries.selectCurrentByReference(referenceId, entityType, ::record).executeAsOneOrNull()

    override fun findLegacySigned(
        referenceId: String,
        processType: String,
        processData: String,
    ): TseTransactionRecord? = queries.selectLegacySigned(referenceId, processType, processData, ::record).executeAsOneOrNull()

    override fun markSuperseded(id: Long): Boolean = queries.markSuperseded(id).value == 1L

    override fun linkReplacement(
        id: Long,
        replacementId: Long,
    ) {
        queries.linkReplacement(replacementId = replacementId, id = id)
    }

    override fun recordResult(
        id: Long,
        result: TseTransactionResult,
    ): TseTransactionRecord? {
        logger.debug("Updating TSE transaction: $id")
        // Read-modify-write rather than "keep the column when the parameter is null" SQL: a COALESCE over a
        // TIMESTAMP cast is not safe on SQLite, where that cast has numeric affinity. The UPDATE writes all ten
        // columns from this snapshot, so a column another writer changed between the SELECT and the UPDATE would be
        // overwritten. No such writer exists: the signer is the only writer of a row's result columns, and it writes
        // them in one short transaction per step.
        val stored = findById(id) ?: return null
        queries.updateResult(
            processDataHash = result.processDataHash ?: stored.processDataHash,
            signature = result.signature ?: stored.signature,
            endTime = result.endTime ?: stored.endTime,
            exportedFileReference = result.exportedFileReference ?: stored.exportedFileReference,
            tseTimestamp = result.tseTimestamp ?: stored.tseTimestamp,
            signatureCounter = result.signatureCounter ?: stored.signatureCounter,
            signatureAlgorithm = result.signatureAlgorithm ?: stored.signatureAlgorithm,
            publicKey = result.publicKey ?: stored.publicKey,
            certificate = result.certificate ?: stored.certificate,
            state = (result.state ?: stored.state).name,
            id = id,
        )
        logger.info("TSE transaction updated: ID=$id, sigCounter=${result.signatureCounter}")
        return findById(id)
    }

    override fun findCompleted(
        limit: Int,
        offset: Int,
    ): List<TseTransactionRecord> = queries.selectCompleted(limit.toLong(), offset.toLong(), ::record).executeAsList()

    override fun supersededLinkedTo(ids: Collection<Long>): List<TseTransactionRecord> =
        ids
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectSupersededLinkedTo(chunk, ::record).executeAsList() }
            .sortedBy { it.id }

    override fun supersededByReference(
        entityTypes: Collection<String>,
        referenceIds: Collection<String>,
    ): List<TseTransactionRecord> {
        val types = entityTypes.distinct()
        if (types.isEmpty()) return emptyList()
        return referenceIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectSupersededByReference(entityTypes = types, referenceIds = chunk, mapper = ::record).executeAsList() }
            .sortedWith(TANR_THEN_ID)
    }

    override fun startedByReference(
        entityTypes: Collection<String>,
        referenceIds: Collection<String>,
    ): List<TseTransactionRecord> {
        val types = entityTypes.distinct()
        if (types.isEmpty()) return emptyList()
        return referenceIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectStartedByReference(entityTypes = types, referenceIds = chunk, mapper = ::record).executeAsList() }
            .sortedWith(TANR_THEN_ID)
    }

    /** One row of the explicit column list every select in `TseTransaction.sq` shares, in the record's order. */
    @Suppress("LongParameterList")
    private fun record(
        id: Long,
        tseSerialNumber: String?,
        tseSerialHex: String?,
        transactionNumber: Long?,
        processType: String?,
        processDataHash: String?,
        signature: String?,
        startTime: LocalDateTime?,
        endTime: LocalDateTime?,
        clientId: String?,
        tseMode: String,
        referenceId: String?,
        entityType: String?,
        exportedFileReference: String?,
        tseTimestamp: Long?,
        tseStartTimestamp: Long?,
        signatureCounter: Long?,
        signatureAlgorithm: String?,
        logTimeFormat: String?,
        publicKey: String?,
        certificate: String?,
        state: String,
        supersededById: Long?,
    ) = TseTransactionRecord(
        id = id,
        tseSerialNumber = tseSerialNumber,
        tseSerialHex = tseSerialHex,
        transactionNumber = transactionNumber,
        processType = processType,
        processDataHash = processDataHash,
        signature = signature,
        startTime = startTime,
        endTime = endTime,
        clientId = clientId,
        tseMode = TseMode.valueOf(tseMode),
        referenceId = referenceId,
        entityType = entityType,
        exportedFileReference = exportedFileReference,
        tseTimestamp = tseTimestamp,
        tseStartTimestamp = tseStartTimestamp,
        signatureCounter = signatureCounter,
        signatureAlgorithm = signatureAlgorithm,
        logTimeFormat = logTimeFormat,
        publicKey = publicKey,
        certificate = certificate,
        state = TseTransactionState.valueOf(state),
        supersededById = supersededById,
    )

    private companion object {
        /** Ids per `IN` list, below every engine's bind-parameter limit. */
        const val IN_LIST_CHUNK = 500

        /** `transaction_number` with a row without one first (as Kotlin's `sortedBy` orders a null), then id. */
        val TANR_THEN_ID: Comparator<TseTransactionRecord> =
            compareBy<TseTransactionRecord, Long?>(nullsFirst()) { it.transactionNumber }.thenBy { it.id }
    }
}
