package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.db.Transactor

/** A [Transactor] over the engine, for tests whose service now takes one. */
fun testTransactor(): Transactor = DatabaseFactory.engine().transactor
