package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl

/** The real employee repository over the engine, as the server wires it. */
fun testEmployeeRepository(): EmployeeRepositoryImpl = EmployeeRepositoryImpl(DatabaseFactory.engine())
