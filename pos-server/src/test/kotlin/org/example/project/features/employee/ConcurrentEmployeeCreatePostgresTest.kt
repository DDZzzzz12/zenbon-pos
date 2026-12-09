package org.example.project.features.employee

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.setup.SetupSteps
import org.example.project.features.employee.data.service.EmployeeServiceImpl
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.setup.data.service.InitialSetupServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.employeeService
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.koin.core.context.stopKoin
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals

/**
 * Two creates of the same role at the same moment on real PostgreSQL. Both read the highest employee
 * number before either inserts, so without `PlatformLocks.EMPLOYEE_CREATE` both picked the same number
 * and the second failed on the unique constraint (a 500). The lock serialises the number allocation.
 * The owner setup allocates from the same "A" prefix as an ADMIN create, so it takes the same lock.
 *
 * H2 could not show this: the race needs two READ_COMMITTED transactions open at once on a real server. On TestDb (its own
 * database on the embedded Postgres; was `postgresTest` on the Exposed-created schema).
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Concurrent employee creates get distinct numbers on real PostgreSQL")
class ConcurrentEmployeeCreatePostgresTest {
    private lateinit var db: TestDbScope
    private lateinit var service: EmployeeServiceImpl
    private lateinit var setup: InitialSetupServiceImpl
    private lateinit var adminId: String

    @BeforeAll
    fun startDatabase() {
        stopKoin()
        db = TestDbScope.open()
        // Not an "A…" number: getNextEmployeeNumber("A") takes the lexicographically highest "A%" number, and
        // "ADM001" sorts above every "A0nn", so each ADMIN create would be answered "A001" again.
        adminId =
            db.seed
                .admin(employeeNumber = "Z-ADMIN")
                .id
                .toString()
        service = db.employeeService()
        setup =
            InitialSetupServiceImpl(
                db.seed.repository(),
                db.seed.repository(),
                db.seed.repository(),
                db.seed.repository(),
                db.seed.repository(),
                db.seed.repository(),
                db.engine.transactor,
                ShopConfigurationManager,
                db.engine,
            )
    }

    @AfterAll
    fun stopDatabase() {
        stopKoin()
        db.close()
    }

    private suspend fun create(username: String): EmployeeDto.EmployeeResponseDto =
        service.createEmployee(
            employeeId = adminId,
            employeeRequest = EmployeeDto.CreateEmployeeRequestDto(username = username, password = "secret123", role = "CASHIER"),
            actorCapabilities = Capability.entries.toSet(),
        )

    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun `two simultaneous cashier creates both succeed with different numbers`() =
        runBlocking {
            val numbers = mutableListOf<String>()
            withTimeout(120_000) {
                repeat(ROUNDS) { round ->
                    val start = CountDownLatch(2)
                    val pair =
                        listOf("a", "b").map { side ->
                            GlobalScope.async(Dispatchers.IO) {
                                start.countDown()
                                start.await()
                                create("race-$round-$side")
                            }
                        }
                    val created = pair.awaitAll()
                    numbers += created.map { it.employeeNumber }
                }
            }
            assertEquals(ROUNDS * 2, numbers.toSet().size, "duplicate employee numbers: $numbers")
        }

    private suspend fun ownerSetup(username: String) =
        setup.executeSetupStep(
            InitialSetupDto.InitialSetupRequestDto(
                setupStep = SetupSteps.OWNER_SETUP,
                data =
                    InitialSetupDto.OwnerSetupRequestDto(
                        adminUsername = username,
                        adminPassword = "Owner!2345",
                        adminEmail = "$username@example.com",
                        adminFirstName = "Race",
                        adminLastName = "Owner",
                        adminPin = "1234",
                    ),
            ),
        )

    /**
     * An owner setup and an ADMIN create at the same moment both draw the next "A" number. Without the
     * lock in `executeOwnerSetup` the two read the same highest number and one fails on the unique constraint.
     */
    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun `a simultaneous owner setup and admin create both succeed with different numbers`() =
        runBlocking {
            val usernames = mutableListOf<String>()
            withTimeout(120_000) {
                repeat(ROUNDS) { round ->
                    val start = CountDownLatch(2)
                    val owner = "owner-$round"
                    val admin = "race-admin-$round"
                    val pair =
                        listOf(
                            GlobalScope.async(Dispatchers.IO) {
                                start.countDown()
                                start.await()
                                ownerSetup(owner)
                            },
                            GlobalScope.async(Dispatchers.IO) {
                                start.countDown()
                                start.await()
                                service.createEmployee(
                                    employeeId = adminId,
                                    employeeRequest = EmployeeDto.CreateEmployeeRequestDto(username = admin, password = "secret123", role = "ADMIN"),
                                    actorCapabilities = Capability.entries.toSet(),
                                )
                            },
                        )
                    pair.awaitAll()
                    usernames += listOf(owner, admin)
                }
            }
            val numbers =
                db.seed.read {
                    val repository = db.seed.repository<EmployeeRepository>()
                    usernames.map { name -> checkNotNull(repository.getEmployeeByUsername(name)) { "no account '$name'" }.employeeNumber }
                }
            assertEquals(ROUNDS * 2, numbers.toSet().size, "duplicate employee numbers: $numbers")
            assertEquals(true, numbers.all { it.startsWith("A") }, "unexpected numbers: $numbers")
        }

    private companion object {
        const val ROUNDS = 10
    }
}
