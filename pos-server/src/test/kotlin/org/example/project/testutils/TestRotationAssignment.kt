package org.example.project.testutils

import org.example.project.core.config.OrderRotationCursorStore
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.database.DatabaseFactory
import org.example.project.features.order.data.service.RotationAssignmentServiceImpl
import org.example.project.features.table.data.service.TableSessionLifecycle

/** The real rotation-cursor store over the engine, as the server wires it. */
fun testOrderRotationCursorStore(): OrderRotationCursorStore =
    OrderRotationCursorStore(DatabaseFactory.engine(), testConfigurationRepository(), testShopInfoRepository())

/** The real rotation pick over the engine and [ShopConfigurationManager], as the server wires it. */
fun testRotationAssignmentService(): RotationAssignmentServiceImpl =
    RotationAssignmentServiceImpl(
        employeeRepository = testEmployeeRepository(),
        configManager = ShopConfigurationManager,
        permissionGroups = testPermissionGroupRepository(),
        employeeInfoRepository = testEmployeeInfoRepository(),
        cursor = testOrderRotationCursorStore(),
        tx = testTransactor(),
    )

/** The real SQL session lifecycle over the engine, as the server wires it. */
fun testTableSessionLifecycle(): TableSessionLifecycle =
    TableSessionLifecycle(testTableSessionRepository(), testRTableRepository(), testOrderRepositories().orderItems)
