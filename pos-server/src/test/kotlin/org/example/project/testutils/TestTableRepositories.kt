package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.bill.data.repository.BillNumberSequenceRepositoryImpl
import org.example.project.features.bill.data.repository.BillPromotionRepositoryImpl
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.data.repository.BillVatDetailRepositoryImpl
import org.example.project.features.bill.data.service.BillNumberAllocator
import org.example.project.features.bill.mapper.BillRelationLoader
import org.example.project.features.bill.mapper.BillViews
import org.example.project.features.order.data.repository.CancellationRepositoryImpl
import org.example.project.features.order.data.repository.ItemTransferRepositoryImpl
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.order.data.repository.OrderNumberSequenceRepositoryImpl
import org.example.project.features.order.data.repository.OrderRepositoryImpl
import org.example.project.features.order.data.service.OrderNumberAllocator
import org.example.project.features.payment.data.repository.PaymentRepositoryImpl
import org.example.project.features.table.data.repository.CombinableTablesRepositoryImpl
import org.example.project.features.table.data.repository.LocationTypeRepositoryImpl
import org.example.project.features.table.data.repository.RTableRepositoryImpl
import org.example.project.features.table.data.repository.TableSessionRepositoryImpl
import org.example.project.features.table.mapper.TableSessionResponses
import org.example.project.features.table.mapper.TableStatusCards
import org.example.project.features.zBon.data.service.ClosingTableRelease
import org.example.project.utils.formatter.currentTimeStamp

/** The real table repository over the engine, as the server wires it. */
fun testRTableRepository(): RTableRepositoryImpl = RTableRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp)

/** The real combinable-tables repository over the engine, as the server wires it. */
fun testCombinableTablesRepository(): CombinableTablesRepositoryImpl = CombinableTablesRepositoryImpl(DatabaseFactory.engine())

/** The real location-type repository over the engine, as the server wires it. */
fun testLocationTypeRepository(): LocationTypeRepositoryImpl = LocationTypeRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp)

/** The real table-session repository over the engine, as the server wires it. */
fun testTableSessionRepository(): TableSessionRepositoryImpl = TableSessionRepositoryImpl(DatabaseFactory.engine())

/** The Z-Bon closing's table and session release over the real table, session and employee repositories, as the server wires it. */
fun testClosingTableRelease(): ClosingTableRelease =
    ClosingTableRelease(
        testRTableRepository(),
        testTableSessionRepository(),
        testTableSessionLifecycle(),
        TableStatusCards(testRTableRepository(), testEmployeeRepository()),
    )

/** The session responses over the real employee, customer and address repositories, as the server wires them. */
fun testTableSessionResponses(): TableSessionResponses =
    TableSessionResponses(testEmployeeRepository(), testCustomerRepository(), testCustomerAddressRepository())

/** The real order-number allocator over the engine, as the server wires it. */
fun testOrderNumberAllocator(): OrderNumberAllocator {
    val engine = DatabaseFactory.engine()
    return OrderNumberAllocator(OrderNumberSequenceRepositoryImpl(engine), engine)
}

/** The real order, order-line, cancellation and item-transfer repositories over the engine, as the server wires them. */
fun testOrderRepositories(): TestOrderRepositories {
    val engine = DatabaseFactory.engine()
    return TestOrderRepositories(
        orders = OrderRepositoryImpl(engine, ::currentTimeStamp),
        orderItems = OrderItemRepositoryImpl(engine, ::currentTimeStamp),
        cancellations = CancellationRepositoryImpl(engine, ::currentTimeStamp),
        itemTransfers = ItemTransferRepositoryImpl(engine, ::currentTimeStamp),
    )
}

/** The real bill-number allocator over the engine, as the server wires it. */
fun testBillNumberAllocator(): BillNumberAllocator {
    val engine = DatabaseFactory.engine()
    return BillNumberAllocator(BillNumberSequenceRepositoryImpl(engine), engine)
}

/** The real bill, VAT-detail, payment and bill-promotion repositories over the engine, as the server wires them. */
fun testBillRepositories(): TestBillRepositories {
    val engine = DatabaseFactory.engine()
    return TestBillRepositories(
        bills = BillRepositoryImpl(engine, testBillNumberAllocator()),
        vatDetails = BillVatDetailRepositoryImpl(engine),
        payments = PaymentRepositoryImpl(engine),
        billPromotions = BillPromotionRepositoryImpl(engine),
    )
}

/** The bill relation loader over the real bill and order-line repositories, as the server wires it. */
fun testBillRelationLoader(): BillRelationLoader = BillRelationLoader(testBillRepositories().bills, testOrderRepositories().orderItems)

/** The bill views over the real repositories on the engine, as the server wires them. */
fun testBillViews(): BillViews {
    val bills = testBillRepositories()
    val orders = testOrderRepositories()
    return BillViews(
        bills = bills.bills,
        vatDetails = bills.vatDetails,
        payments = bills.payments,
        billPromotions = bills.billPromotions,
        orderItems = orders.orderItems,
        orders = orders.orders,
        sessions = testTableSessionRepository(),
        tables = testRTableRepository(),
        employees = testEmployeeRepository(),
        redeems = testVoucherRedeemRepository(),
        vouchers = testVoucherRepository(),
    )
}
