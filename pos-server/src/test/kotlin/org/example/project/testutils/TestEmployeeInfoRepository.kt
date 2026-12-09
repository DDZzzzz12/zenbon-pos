package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.employee.data.repository.EmployeeInfoRepositoryImpl

/** The real personnel-record repository over the engine, as the server wires it. */
fun testEmployeeInfoRepository(): EmployeeInfoRepositoryImpl = EmployeeInfoRepositoryImpl(DatabaseFactory.engine())
