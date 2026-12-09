package org.example.project.testutils

import kotlinx.datetime.LocalDateTime
import org.example.project.database.DatabaseFactory
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.utils.formatter.currentTimeStamp

/** The production [InvoiceRecordRepositoryImpl] over the engine, for tests that run inside `transaction {}`. */
fun testInvoiceRecordRepository(clock: () -> LocalDateTime = ::currentTimeStamp) = InvoiceRecordRepositoryImpl(DatabaseFactory.engine(), clock)
