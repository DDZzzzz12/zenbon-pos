package org.example.project.testutils.seed.invoicing

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import java.util.UUID

// JDBC `getObject` values of a TestDb row, as the snapshot rows of this package type them (step 5 S4j).

internal fun longOf(value: Any?): Long? = (value as Number?)?.toLong()

internal fun intOf(value: Any?): Int? = (value as Number?)?.toInt()

internal fun uuidOf(value: Any?): UUID? =
    when (value) {
        null -> null
        is UUID -> value
        else -> UUID.fromString(value.toString())
    }

internal fun dateTimeOf(value: Any?): LocalDateTime? =
    when (value) {
        null -> null
        is java.sql.Timestamp -> value.toLocalDateTime().toKotlinLocalDateTime()
        is java.time.LocalDateTime -> value.toKotlinLocalDateTime()
        else -> LocalDateTime.parse(value.toString().replace(' ', 'T'))
    }
