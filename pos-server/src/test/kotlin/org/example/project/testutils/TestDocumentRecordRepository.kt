package org.example.project.testutils

import kotlinx.datetime.LocalDateTime
import org.example.project.database.DatabaseFactory
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.utils.formatter.currentTimeStamp

/** The production [DocumentRecordRepositoryImpl] over the engine, for tests that run inside `transaction {}`. */
fun testDocumentRecordRepository(clock: () -> LocalDateTime = ::currentTimeStamp) = DocumentRecordRepositoryImpl(DatabaseFactory.engine(), clock)
