package org.example.project.testutils.seed.services

import org.example.project.core.config.ShopConfigurationManager
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.features.table.data.service.RTableServiceImpl
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.table.data.service.TableSessionOwnerPolicyImpl
import org.example.project.features.table.mapper.TableSessionResponses
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.fiscal

// The table service built by hand on a TestDbScope (step 5 S4l), as the service tests built it over the engine
// (`testTableSessionLifecycle`, `testRTableRepository`, `testTableSessionRepository`, `testTableSessionResponses`,
// `testOrderRepositories`, `testCombinableTablesRepository`, `testEmployeeRepository`, `testTransactor`,
// `testLocationTypeRepository`, `testOperationAuditor`): the same production classes and arguments, on the scope's
// engine. The item service is the test's own (the tests stub or decorate it).

/** The SQL session lifecycle on the scope's engine (`testTableSessionLifecycle`). */
fun TestDbScope.tableSessionLifecycle(): TableSessionLifecycle = TableSessionLifecycle(seed.repository(), seed.repository(), seed.repository())

/** The session responses over the scope's employee, customer and address repositories (`testTableSessionResponses`). */
fun TestDbScope.tableSessionResponses(): TableSessionResponses = TableSessionResponses(seed.repository(), seed.repository(), seed.repository())

/** `RTableServiceImpl` with [orderItemService], its owner policy over [rotation], on [ShopConfigurationManager]. */
fun TestDbScope.rTableService(
    orderItemService: OrderItemService,
    rotation: RotationAssignmentService = rotationAssignmentService(),
): RTableServiceImpl =
    RTableServiceImpl(
        lifecycle = tableSessionLifecycle(),
        configManager = ShopConfigurationManager,
        tableRepository = seed.repository(),
        sessions = seed.repository(),
        sessionResponses = tableSessionResponses(),
        transferRepository = seed.repository(),
        orderItems = seed.repository(),
        orderItemService = orderItemService,
        combinableTablesRepository = seed.repository(),
        employees = seed.repository(),
        tx = engine.transactor,
        locationTypes = seed.repository(),
        auditor = fiscal.operationAuditor(),
        ownerPolicy = TableSessionOwnerPolicyImpl(employees = seed.repository(), rotationAssignmentService = rotation),
    )

/**
 * `SELECT … FROM r_table WHERE table_id = ? FOR UPDATE` in the CALLER's open transaction (call it inside
 * `engine.transactor.run`): the plain row lock the Exposed `RTable.find { … }.forUpdate()` took, which the lock tests
 * race against `RTableRepository.lockRow`. True when the row exists.
 */
fun TestDbScope.selectTableForUpdate(tableId: Long): Boolean =
    engine.driver
        .executeQuery(
            identifier = null,
            sql = "SELECT table_id FROM r_table WHERE table_id = ? FOR UPDATE",
            mapper = { cursor ->
                app.cash.sqldelight.db.QueryResult
                    .Value(cursor.next().value)
            },
            parameters = 1,
        ) { bindLong(0, tableId) }
        .value
