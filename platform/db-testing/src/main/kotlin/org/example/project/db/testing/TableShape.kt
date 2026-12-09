package org.example.project.db.testing

data class TableShape(
    val name: String,
    val columns: List<ColumnShape>,
    val uniqueColumnSets: Set<Set<String>>,
)
