package org.example.project.features.setup

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.enums.setup.SetupSteps
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.initialSetupService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The owner the wizard creates signs receipts, and DSFinV-K's `BEDIENER_NAME` is the personnel record's name read over
 * `employees.info_id` (`EmployeeRecord.infoFirstName`/`infoLastName`, which `employeeDisplayName` formats; the DAO
 * traversal `Employee.employeeInfo` before step 5). This pins that a read in a **new** transaction still finds the
 * names the operator typed. On TestDb.
 */
@Tag("testdb")
@DisplayName("Owner setup — the owner's HR name is what the DSFinV-K export reads")
class OwnerSetupBedienerNameTest {
    private lateinit var db: TestDbScope
    private val setup by lazy { db.initialSetupService() }

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun tearDown() = db.close()

    @Test
    fun `the owner's first and last name reach Employee employeeInfo fullName`() =
        runBlocking {
            setup.executeSetupStep(
                InitialSetupDto.InitialSetupRequestDto(
                    setupStep = SetupSteps.OWNER_SETUP,
                    data =
                        InitialSetupDto.OwnerSetupRequestDto(
                            adminUsername = "owner",
                            adminPassword = "Owner!2345",
                            adminEmail = "owner@example.com",
                            adminFirstName = "Grace",
                            adminLastName = "Hopper",
                            adminPin = "4321",
                        ),
                ),
            )

            val ownerId =
                db.seed.read {
                    db.seed
                        .repository<EmployeeRepository>()
                        .getEmployeeByUsername("owner")
                        ?.id
                }
            assertNotNull(ownerId, "owner setup created no account")

            val owner = db.seed.read { db.seed.repository<EmployeeRepository>().getEmployeeById(ownerId)!! }
            assertNotNull(owner.infoFirstName, "employees.info_id does not reach the owner's personnel record")
            val fullName = owner.fullName

            assertEquals("Grace Hopper", fullName, "the owner's receipts would not carry the name entered in the wizard")
        }
}
