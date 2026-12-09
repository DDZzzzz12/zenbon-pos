package org.example.project.testutils.seed.services

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime

// Typed views of a `TestSql.rows` value (step 5 S4l): the driver hands back `java.sql.Timestamp` for a `timestamp`
// column and `Int`/`Long` by column width; the tests compare with the kotlinx/Long values the entities gave them.

/** A `timestamp` column value as the kotlinx `LocalDateTime` the entity read; null stays null. */
fun Any?.asLocalDateTime(): LocalDateTime? =
    when (this) {
        null -> null
        is java.sql.Timestamp -> toLocalDateTime().toKotlinLocalDateTime()
        is java.time.LocalDateTime -> toKotlinLocalDateTime()
        is LocalDateTime -> this
        else -> LocalDateTime.parse(toString().replace(' ', 'T'))
    }

/** An integer column value as a Long; null stays null. */
fun Any?.asLong(): Long? = (this as Number?)?.toLong()
