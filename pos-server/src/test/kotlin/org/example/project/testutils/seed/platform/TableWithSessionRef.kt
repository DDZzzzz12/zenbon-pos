package org.example.project.testutils.seed.platform

/** `TestData.createTableWithSession`'s result on TestDb (step 5 S4g): the table and its open session as row handles. */
data class TableWithSessionRef(
    val table: TableRef,
    val session: SessionRef,
)
