package org.example.project.features.auth.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.auth.domain.repository.RefreshTokenRepository
import org.example.project.features.auth.domain.repository.RefreshTokenRow
import org.example.project.platform.db.PlatformDatabases
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [RefreshTokenRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Returns plain data rows; never
 * throws PosException and never opens its own transaction (the service owns it through `Transactor.run`).
 */
@OptIn(ExperimentalUuidApi::class)
class RefreshTokenRepositoryImpl(
    engine: DatabaseEngine,
) : RefreshTokenRepository {
    private val queries = PlatformDatabases.create(engine.driver).refreshTokenQueries

    override fun insert(
        jti: String,
        tokenHash: String,
        employeeId: String,
        deviceId: String,
        issuedAt: LocalDateTime,
        expiresAt: LocalDateTime,
    ) {
        queries.insert(
            id = UUID.randomUUID().toKotlinUuid(),
            jti = jti,
            tokenHash = tokenHash,
            employeeId = UUID.fromString(employeeId).toKotlinUuid(),
            deviceId = deviceId,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
        )
    }

    override fun findByJti(jti: String): RefreshTokenRow? = queries.selectByJti(jti, ::toRow).executeAsOneOrNull()

    override fun markRevoked(
        jti: String,
        replacedByJti: String?,
        now: LocalDateTime,
    ) {
        queries.markRevoked(now = now, replacedByJti = replacedByJti, jti = jti)
    }

    override fun revokeAllForEmployee(
        employeeId: String,
        now: LocalDateTime,
    ): Int = queries.revokeAllForEmployee(now = now, employeeId = UUID.fromString(employeeId).toKotlinUuid()).value.toInt()

    override fun deleteExpired(now: LocalDateTime): Int = queries.deleteExpired(now).value.toInt()

    @Suppress("LongParameterList")
    private fun toRow(
        jti: String,
        tokenHash: String,
        employeeId: kotlin.uuid.Uuid,
        deviceId: String,
        issuedAt: LocalDateTime,
        expiresAt: LocalDateTime,
        revokedAt: LocalDateTime?,
        replacedByJti: String?,
    ) = RefreshTokenRow(
        jti = jti,
        tokenHash = tokenHash,
        employeeId = employeeId.toJavaUuid().toString(),
        deviceId = deviceId,
        issuedAt = issuedAt,
        expiresAt = expiresAt,
        revokedAt = revokedAt,
        replacedByJti = replacedByJti,
    )
}
