package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.printer.data.repository.PrintJobHistoryRepositoryImpl
import org.example.project.features.printer.data.repository.PrinterConfigurationRepositoryImpl
import org.example.project.features.printer.data.repository.PrinterLocationRepositoryImpl

/** The real printer-configuration repository over the engine, as the server wires it. */
fun testPrinterConfigurationRepository(): PrinterConfigurationRepositoryImpl = PrinterConfigurationRepositoryImpl(DatabaseFactory.engine())

/** The real print-job-history repository over the engine, as the server wires it (host-zone clock). */
fun testPrintJobHistoryRepository(): PrintJobHistoryRepositoryImpl = PrintJobHistoryRepositoryImpl(DatabaseFactory.engine())

/** The real printer-location repository over the engine, as the server wires it. */
fun testPrinterLocationRepository(): PrinterLocationRepositoryImpl = PrinterLocationRepositoryImpl(DatabaseFactory.engine())
