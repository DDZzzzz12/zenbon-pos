package org.example.project.features.table.data.repository

/**
 * The `LIMIT`/`OFFSET` a table or room-element list binds, from the request's optional [limit] and [offset]
 * with the page behaviour the clients were built against: [limit] applies only when [offset] is null or
 * positive, an [offset] of 0 or below returns everything (as the former Exposed list did for any offset that was not
 * positive), and a negative [limit] is no limit. No engine is ever handed a negative `LIMIT` or `OFFSET`.
 */
internal data class ListPage(
    val limit: Long,
    val offset: Long,
) {
    companion object {
        fun of(
            limit: Int?,
            offset: Int?,
        ): ListPage {
            if (offset != null && offset <= 0) return ListPage(Int.MAX_VALUE.toLong(), 0)
            val size = if (limit == null || limit < 0) Int.MAX_VALUE else limit
            return ListPage(size.toLong(), (offset ?: 0).toLong())
        }
    }
}
