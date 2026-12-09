package org.example.project.testutils.seed

import org.example.project.core.domain.enums.product.ProductType
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import java.math.BigDecimal

// Small TestSeed lookups the H2 tests did through the entities (`ShopInfo.all().first()`, `Employee.find { username eq … }`)
// and `TestData.createProduct` with a BigDecimal price, for the folders moved onto TestDb (step 5, S4b).

/** The lowest-id shop, or null when there is none (`ShopInfo.all().firstOrNull()`). */
fun TestSeed.firstShopOrNull(): ShopInfoRecord? = read { repository<ShopInfoRepository>().findAll() }.minByOrNull { it.shopId }

/** The lowest-id shop (`ShopInfo.all().first()`). */
fun TestSeed.firstShop(): ShopInfoRecord = firstShopOrNull() ?: error("no shop")

/** Employee [username], or null. */
fun TestSeed.employeeOrNull(username: String): EmployeeRecord? = read { repository<EmployeeRepository>().getEmployeeByUsername(username) }

/** Employee [id]. */
fun TestSeed.employeeById(id: java.util.UUID): EmployeeRecord = read { repository<EmployeeRepository>().getEmployeeById(id) } ?: error("no employee $id")

/** The `admin` employee, created ([TestSeed.admin]'s defaults) when there is none yet. */
fun TestSeed.adminOrNew(): EmployeeRecord = employeeOrNull("admin") ?: admin()

/** The bill whose `deleted_bill_id` is [billId]: the Storno of [billId]. */
fun TestSeed.stornoOf(billId: Long): Long =
    read {
        val reversals = repository<org.example.project.features.bill.domain.repository.BillRepository>().reversalsOf(listOf(billId))
        listOfNotNull(reversals[billId]).single().billId
    }

/** Bill [billId]'s record. */
fun TestSeed.billRecord(billId: Long): org.example.project.features.bill.domain.models.BillRecord =
    read { repository<org.example.project.features.bill.domain.repository.BillRepository>().findRecord(billId) } ?: error("no bill $billId")

private val orderItemFixtures =
    java.util.concurrent.atomic
        .AtomicInteger()

/** `TestData.createOrderItemInSession`: one 5.00 line in session [sessionId] at VAT A, on a fresh category and product, set to [status]; its id. */
fun TestSeed.orderItemInSession(
    sessionId: Long,
    status: org.example.project.core.domain.enums.order.ItemStatus,
): Long {
    val n = orderItemFixtures.incrementAndGet()
    val vat = defaultVatRates().first()
    val category = category("OIS Cat $n")
    val product = product(category.id, "OIS Product $n", "OIS_P$n", "5.0000")
    return orderItem(sessionId, product.id, "5.00", vat, status)
}

/** `TestData.createProduct`:a product of category [categoryId] through the repository, its price a BigDecimal. */
fun TestSeed.createProduct(
    categoryId: Int,
    productName: String = "Test Product",
    productNumber: String = "PRD001",
    price: BigDecimal = BigDecimal("9.9900"),
    productType: ProductType = ProductType.FOOD,
): ProductRecord = product(categoryId, productName, productNumber, price.toPlainString(), productType)
