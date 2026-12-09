package org.example.project.features.tse

import org.example.project.db.Isolation
import org.example.project.db.Transactor

/**
 * A [Transactor] that can lose a commit acknowledgement: once [loseNextAck] is armed, the next write transaction
 * runs and commits on [delegate], and then the caller gets an [java.sql.SQLException] as if the connection had dropped
 * before the commit's reply arrived. The row is in the database; the caller cannot know it. Used to pin the
 * check-first branches a repeated write takes after such a lost acknowledgement (follow-up 6(e)).
 */
class LostAckTransactor(
    private val delegate: Transactor,
) : Transactor {
    private var armed = false

    /** How many acknowledgements were lost so far. */
    var lostAcks = 0
        private set

    /** Loses the acknowledgement of the write transaction that is running now, or of the next one. */
    fun loseNextAck() {
        armed = true
    }

    override suspend fun <T> run(
        write: Boolean,
        isolation: Isolation,
        block: () -> T,
    ): T {
        val result = delegate.run(write, isolation, block)
        if (write && armed) {
            armed = false
            lostAcks++
            throw java.sql.SQLException("connection lost after commit, acknowledgement not received")
        }
        return result
    }

    override suspend fun <T> runIndependent(block: () -> T): T = delegate.runIndependent(block)

    override fun isInTransaction(): Boolean = delegate.isInTransaction()
}
