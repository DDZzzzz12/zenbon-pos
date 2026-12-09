package org.example.project.features.printer.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.printer.domain.models.PrinterSetupRecord
import org.example.project.features.printer.domain.repository.PrinterConfigurationRepository

/**
 * [PrinterConfigurationRepository] on any [DatabaseEngine] (SQLite or PostgreSQL):
 * one set of queries (`Printer.sq`). Never opens a transaction; the calling service owns it.
 */
class PrinterConfigurationRepositoryImpl(
    engine: DatabaseEngine,
) : PrinterConfigurationRepository {
    private val queries = EcrDatabases.create(engine.driver).printerQueries

    override fun getDefaultPrinter(): PrinterSetupRecord? = queries.selectDefaultSetup().executeAsOneOrNull()?.toRecord()

    override fun getPrinterById(id: Long): PrinterSetupRecord? = queries.selectSetupById(id).executeAsOneOrNull()?.toRecord()
}
