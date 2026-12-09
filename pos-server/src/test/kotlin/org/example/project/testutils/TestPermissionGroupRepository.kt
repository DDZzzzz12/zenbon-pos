package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.employee.data.repository.PermissionGroupRepositoryImpl

/** The real permission group repository over the engine, as the server wires it. */
fun testPermissionGroupRepository(): PermissionGroupRepositoryImpl = PermissionGroupRepositoryImpl(DatabaseFactory.engine())
