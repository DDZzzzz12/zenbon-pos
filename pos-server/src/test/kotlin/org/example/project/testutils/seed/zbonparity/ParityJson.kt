package org.example.project.testutils.seed.zbonparity

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A DTO recorded as one line per leaf (an `employeeId` is a random UUID, rendered `uuid`) (`<key>.<path>` TAB value), so a mismatch names the field. Keys of wall-clock
 * timestamps are masked to `t` when [maskTimes] is set (a closing the test made by hand carries today's date).
 */
object ParityJson {
    private val json = Json { encodeDefaults = true }
    private val timeKeys = setOf("startTime", "endTime", "createdAt", "redeemedAt")

    fun <T> put(
        lines: ParityLines,
        key: String,
        serializer: KSerializer<T>,
        value: T,
        maskTimes: Boolean,
    ) = flatten(lines, key, json.encodeToJsonElement(serializer, value), maskTimes)

    private fun flatten(
        lines: ParityLines,
        path: String,
        element: JsonElement,
        maskTimes: Boolean,
    ) {
        when (element) {
            is JsonObject ->
                element.forEach { (name, child) ->
                    if (name == "employeeId" &&
                        child is JsonPrimitive &&
                        child !is JsonNull
                    ) {
                        lines.put("$path.$name", "uuid")
                    } else if (maskTimes &&
                        name in timeKeys &&
                        child is JsonPrimitive &&
                        child !is JsonNull
                    ) {
                        lines.put("$path.$name", "t")
                    } else {
                        flatten(lines, "$path.$name", child, maskTimes)
                    }
                }
            is JsonArray -> {
                lines.put("$path.size", element.size)
                element.forEachIndexed { i, child -> flatten(lines, "$path[$i]", child, maskTimes) }
            }
            is JsonNull -> lines.put(path, null)
            is JsonPrimitive -> lines.put(path, element.content)
        }
    }
}
