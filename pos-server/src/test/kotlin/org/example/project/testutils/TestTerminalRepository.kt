package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.terminal.data.repository.TerminalRepositoryImpl

/** The real terminal repository over the engine, as the server wires it. */
fun testTerminalRepository(): TerminalRepositoryImpl = TerminalRepositoryImpl(DatabaseFactory.engine())
