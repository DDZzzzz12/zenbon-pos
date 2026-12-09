package org.example.project.utils

/** The most ids one `IN` list binds: far below PostgreSQL's 32767 and SQLite's 32766 bind-parameter limits. */
const val IN_LIST_CHUNK = 500

/**
 * Runs [read] over the distinct elements of this collection in chunks of at most [IN_LIST_CHUNK] and concatenates the
 * results in chunk order, so a batched `IN` read of any size stays below every engine's bind-parameter limit. An
 * empty collection runs no read.
 */
fun <K, R> Collection<K>.readInChunks(read: (List<K>) -> List<R>): List<R> = distinct().chunked(IN_LIST_CHUNK).flatMap(read)

/**
 * Runs [write] over the distinct elements of this collection in chunks of at most [IN_LIST_CHUNK] and returns the sum
 * of the row counts it reports, so a batched `IN` write of any size stays below every engine's bind-parameter limit.
 * An empty collection runs no write and returns 0.
 */
fun <K> Collection<K>.writeInChunks(write: (List<K>) -> Long): Int = distinct().chunked(IN_LIST_CHUNK).sumOf(write).toInt()
