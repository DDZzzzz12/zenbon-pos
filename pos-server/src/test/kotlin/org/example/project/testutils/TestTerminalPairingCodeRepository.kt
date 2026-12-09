package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.terminal.data.repository.TerminalPairingCodeRepositoryImpl

/** The real pairing-code repository over the engine, as the server wires it. */
fun testTerminalPairingCodeRepository(): TerminalPairingCodeRepositoryImpl = TerminalPairingCodeRepositoryImpl(DatabaseFactory.engine())
