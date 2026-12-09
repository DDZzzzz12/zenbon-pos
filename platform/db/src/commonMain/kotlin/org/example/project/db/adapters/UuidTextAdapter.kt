package org.example.project.db.adapters

import app.cash.sqldelight.ColumnAdapter
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * [Uuid] as lower-case canonical text (`6f9619ff-8b86-d011-b42d-00c04fc964ff`). Postgres `uuid` columns
 * return the same form, so one adapter serves both engines. Decoding rejects malformed text with
 * [IllegalArgumentException].
 */
@OptIn(ExperimentalUuidApi::class)
object UuidTextAdapter : ColumnAdapter<Uuid, String> {
    override fun decode(databaseValue: String): Uuid = Uuid.parse(databaseValue)

    override fun encode(value: Uuid): String = value.toString()
}
