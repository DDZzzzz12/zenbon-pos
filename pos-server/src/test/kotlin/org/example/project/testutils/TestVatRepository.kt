package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.setup.data.repository.VatRepositoryImpl

/** The real VAT repository over the engine, as the server wires it. */
fun testVatRepository(): VatRepositoryImpl = VatRepositoryImpl(DatabaseFactory.engine())
