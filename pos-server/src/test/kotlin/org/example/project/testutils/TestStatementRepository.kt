package org.example.project.testutils

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.database.DatabaseFactory
import org.example.project.features.document.data.repository.BankStatementRecordRepositoryImpl
import kotlin.time.Clock

/** The production [BankStatementRecordRepositoryImpl] over the engine, stamped from the system zone as the server wires it. */
fun testStatementRepository() =
    BankStatementRecordRepositoryImpl(DatabaseFactory.engine(), { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()) })
