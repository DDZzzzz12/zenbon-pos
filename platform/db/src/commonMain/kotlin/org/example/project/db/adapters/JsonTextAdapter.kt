package org.example.project.db.adapters

import app.cash.sqldelight.ColumnAdapter
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

/**
 * A value of type [T] as JSON text. Encoding is compact; decoding tolerates the spacing Postgres `jsonb`
 * normalises to (`["a", "b"]`).
 */
class JsonTextAdapter<T : Any>(
    private val serializer: KSerializer<T>,
    private val json: Json = Json,
) : ColumnAdapter<T, String> {
    override fun decode(databaseValue: String): T = json.decodeFromString(serializer, databaseValue)

    override fun encode(value: T): String = json.encodeToString(serializer, value)
}
