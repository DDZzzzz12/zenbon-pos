package org.example.project.db.archive

import app.cash.sqldelight.db.SqlDriver
import org.example.project.db.EngineKind

/**
 * Work a restore runs inside its transaction, after the data is loaded and verified and before the commit (the
 * restored-path review, the document-path rewrite). A throw rolls the whole restore back.
 */
fun interface RestoreSteps {
    fun inTransaction(
        driver: SqlDriver,
        kind: EngineKind,
    )

    companion object {
        val NONE: RestoreSteps = RestoreSteps { _, _ -> }
    }
}
