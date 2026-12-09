/**
 * Boot seeds: the rows a fresh or existing install needs after its schema is prepared (`BootSchema`).
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.database

import app.cash.sqldelight.db.QueryResult
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.auth.CapabilityBundles
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.db.DatabaseEngine
import org.example.project.features.bank.data.repository.BankAccountRepositoryImpl
import org.example.project.features.bank.data.service.BankAccountSeeder
import org.example.project.features.bank.data.service.StatementAccountResolver
import org.example.project.features.document.data.repository.BankStatementRecordRepositoryImpl
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.document.data.service.InvoiceBackfill
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl
import org.example.project.features.employee.data.repository.PermissionGroupRepositoryImpl
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.setup.data.repository.ShopInfoRepositoryImpl
import org.example.project.features.supplier.data.repository.SupplierRepositoryImpl
import org.example.project.features.supplier.data.service.InvoiceSupplierAssignment
import org.example.project.features.supplier.data.service.SupplierBackfill
import org.example.project.features.supplier.data.service.SupplierResolver
import org.example.project.features.table.data.repository.LocationTypeRepositoryImpl
import org.example.project.features.table.domain.models.NewLocationType
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory
import java.io.File
import java.net.JarURLConnection
import java.util.UUID
import kotlin.time.Clock

/**
 * The boot seeds, on the database engine (step 5 S6; renamed from `SchemaManager` in S7).
 *
 * Until S6 this object also created the schema and repaired it at every start (`SchemaUtils`, cross-area foreign keys,
 * declared indexes). That is gone: the schema is the baseline file (fresh install) or Flyway (existing install), see
 * `BootSchema`, and what drifts is only reported (`SchemaDriftCheck`). What is left is the data a running install
 * needs to exist: location types, system permission groups, fiscal cash books, the terminal-device employee, the
 * release notes and the legacy backfills. Every step is idempotent and runs in its own write transaction.
 */
object BootSeeds {
    private val logger = LoggerFactory.getLogger(BootSeeds::class.java)

    /** The repositories' clock for the boot sweeps: the system zone, like the DI-built ones. */
    private val systemClock: () -> LocalDateTime = { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()) }

    /** Classpath directory holding the Flyway migration scripts. */
    private const val MIGRATION_RESOURCE_DIR = "db/migration"

    /**
     * Filename shape of a release-marker migration: `V{N}__release_{major}_{minor}_{patch}.sql`.
     *
     * The three captured groups ARE the `release_version` primary key of the row the script
     * inserts, which is what lets the release-notes seed skip a release without parsing the SQL.
     */
    private val RELEASE_MARKER_PATTERN = Regex("""^V\d+__release_(\d+)_(\d+)_(\d+)\.sql$""")

    /**
     * The boot seeds: every step in its own write transaction on [engine], in this order. Groups, location types, cash
     * books and the terminal-device employee are fatal; the release notes and the four legacy backfills log an ERROR
     * and continue. Called by `initDB` after the schema is complete, never before.
     */
    suspend fun bootstrapInitialData(engine: DatabaseEngine) {
        try {
            logger.info("Starting system bootstrap...")
            val tx = engine.transactor
            tx.run(write = true) { seedLocationTypes(engine) }
            tx.run(write = true) { reconcileSystemGroups(engine) }
            tx.run(write = true) { seedFiscalCashBooks(engine) }
            // AFTER the groups: the terminal-device employee is put INTO the TERMINAL_DEVICE group.
            tx.run(write = true) { seedTerminalDeviceEmployee(engine) }
            seedReleaseNotes(engine)
            backfillLegacyInvoices(engine)
            backfillSuppliers(engine)
            seedBankAccountFromShopInfo(engine)
            resolveUnassignedStatements(engine)
            logger.info("System bootstrap completed successfully")
        } catch (e: Exception) {
            logger.error("Failed to bootstrap initial data", e)
            throw e
        }
    }

    /**
     * The boot steps that bring restored data level with this build's migrations, run again right after a restore
     * commits (`BootReconcilePostRestoreHook`): a restore loads an older archive straight into the current schema,
     * so a migration's data step newer than the archive never ran on its rows. Reconciles the system permission
     * groups with [CapabilityBundles] (V95's issue-report grants, V130's CASHIER trim), the system flag of the
     * seeded location types (V131) and the release markers the archive predates. Idempotent, like boot.
     */
    suspend fun reconcileAfterRestore(engine: DatabaseEngine) {
        val tx = engine.transactor
        tx.run(write = true) {
            LocationTypeRepositoryImpl(engine).markSystem(org.example.project.core.utils.SystemRecords.LOCATION_TYPE_IDS)
        }
        tx.run(write = true) { reconcileSystemGroups(engine) }
        seedReleaseNotes(engine)
    }

    /**
     * The well-known location types (INDOOR, OUTDOOR, TAKEAWAY, VOUCHER, QUICK_SALE) when none exists, and the
     * system flag on the seeded ones. Runs on the caller's transaction over [engine] (the host tests' `BootDefaults`
     * call it inside their transactor too).
     */
    internal fun seedLocationTypes(engine: DatabaseEngine) {
        val locationTypes = LocationTypeRepositoryImpl(engine)
        if (locationTypes.count() == 0L) {
            listOf(
                NewLocationType("Innenbereich", "Indoor", "室内", isVirtual = false, isTakeaway = false, sortOrder = 1),
                NewLocationType("Außenbereich", "Outdoor", "户外", isVirtual = false, isTakeaway = false, sortOrder = 2),
                NewLocationType("Abholung", "Takeaway", "外卖", isVirtual = false, isTakeaway = true, sortOrder = 3),
                NewLocationType("Gutschein", "Voucher", "代金券", isVirtual = true, isTakeaway = false, sortOrder = 4, isSystem = true),
                NewLocationType("Schnellverkauf", "Quick Sale", "快速销售", isVirtual = true, isTakeaway = false, sortOrder = 5, isSystem = true),
            ).forEach(locationTypes::create)
            logger.info("Seeded 5 default location types")
        }
        // Reconcile the system flag on rows that predate it (a persisted dev database the
        // Flyway V131 backfill never reached); idempotent on a fresh seed.
        locationTypes.markSystem(org.example.project.core.utils.SystemRecords.LOCATION_TYPE_IDS)
    }

    /**
     * Reconciles the system permission groups with [CapabilityBundles] on the caller's transaction over [engine]. It
     * RECONCILES rather than inserts: a database that already has rows also loses the capabilities the migrations
     * removed (V111 takes REPORT_READ and DOCUMENT_READ from TERMINAL_DEVICE), and name and description follow the
     * bundle. Iterates the definitions, not `EmployeeRole.entries`: ACCOUNTANT, AUDITOR and ORDER_ONLY have no role.
     */
    internal fun reconcileSystemGroups(engine: DatabaseEngine) = reconcileSystemGroupsOn(PermissionGroupRepositoryImpl(engine))

    private fun reconcileSystemGroupsOn(groups: PermissionGroupRepositoryImpl) {
        CapabilityBundles.definitions().forEach { definition ->
            groups.reconcileSystemGroup(definition.code, definition.name, definition.description, definition.capabilities)
        }
    }

    /**
     * Gives every shop its fiscal Ladenkasse `cash_book` row.
     *
     * The row used to be created lazily — `fiscalBookFor` on the first sale,
     * Z-Bon or Kassenbuch read — so on a fresh install the back office's cash-book list showed only
     * a book the operator had added (e.g. a Tresor) and no Ladenkasse (E2E 2026-09-20). V84
     * backfilled shops that existed when it ran, but a fresh install baselines Flyway without running
     * its INSERTs, and the setup wizard now creates the book with the shop. This heals a shop set up
     * before that, on the next boot.
     *
     * Idempotent — `fiscalBookFor` reuses an existing fiscal book — so it runs on every boot. Before
     * setup there is no shop and it does nothing.
     */
    internal fun seedFiscalCashBooks(engine: DatabaseEngine) {
        val books = CashBookRecordRepositoryImpl(engine, ::currentTimeStamp)
        ShopInfoRepositoryImpl(engine).findAll().forEach { shop -> books.fiscalBookFor(shop.shopId) }
    }

    /**
     * Ensures the shared login-less `terminal-device` employee exists and holds its capabilities.
     *
     * Same dual-path problem as the permission groups above, one layer further on. An upgraded
     * database gets this row from `V79__release_tse_audit_terminal.sql` steps 6a/6b; a **fresh**
     * install never runs it, because `initDB` builds the schema from the baseline and then calls
     * `FlywayConfig.baselineAtLatest`, which marks V79 applied without ever executing it. The row
     * was therefore missing on every fresh install and `TerminalEmployee.requireRow` answered 500
     * ("Login-less terminal-employee is not provisioned") — so a paired ORDER_STATION could never
     * open a session and sat on its "Serverinstallation ist unvollständig" screen forever. The
     * device-principal order path (`getDeviceTokenClaims`) resolves the same row and failed the same
     * way.
     *
     * Idempotent, which is what makes it correct to call on every boot rather than only when the
     * database looks fresh.
     */
    internal fun seedTerminalDeviceEmployee(engine: DatabaseEngine) {
        val employees = EmployeeRepositoryImpl(engine)
        val employeeId =
            employees.getEmployeeByUsername(TerminalEmployee.USERNAME)?.id
                ?: adoptOrCreateTerminalDeviceEmployee(employees)

        // Re-asserted on every boot, not only on creation. An employee in no permission group
        // resolves to NO capabilities — GroupCapabilityResolver fails closed by design — so a
        // row that exists but is ungrouped reaches nothing at all, and the 403 surfaces nowhere
        // near this code. That has been the same defect three times in this repo (see
        // NoDirectEmployeeCreationTest); re-asserting costs one indexed write per start.
        val grouped = employees.setPermissionGroupByCode(employeeId, EmployeeRole.TERMINAL_DEVICE.name)
        if (!grouped) {
            logger.error(
                "No permission_group with code '{}' — the shared terminal employee is ungrouped " +
                    "and every order station will be refused.",
                EmployeeRole.TERMINAL_DEVICE.name,
            )
        }
    }

    /**
     * Mirrors V79 steps 6a/6b, in that order.
     *
     * 6a: adopt the earliest existing terminal-role employee as the shared account. TERMINAL_DEVICE
     * is a device role, not a person, so normalizing its username/number is safe — and adopting is
     * what stops a second TERMINAL_DEVICE row appearing beside a legacy one. Reached only while the
     * canonical username is still free, exactly like the migration's `NOT EXISTS` guard, because the
     * caller found no employee named [TerminalEmployee.USERNAME] first.
     *
     * 6b: nothing to adopt, so seed a fresh account.
     *
     * The password hash is the empty string, deliberately: no verifier accepts it, so the account
     * cannot be logged into. It exists only to give a login-less station a real employee id to
     * attribute orders to for fiscal purposes, and must never be a usable credential.
     */
    private fun adoptOrCreateTerminalDeviceEmployee(employees: EmployeeRepository): UUID {
        // The exact stored string, as V79's `role = 'TERMINAL_DEVICE'`: a legacy BASIC_EMPLOYEE or TERMINAL
        // row reads as TERMINAL_DEVICE but is not adopted.
        val adoptable = employees.findOldestByStoredRole(EmployeeRole.TERMINAL_DEVICE.name)

        if (adoptable != null) {
            employees.renameAccount(adoptable.id, TerminalEmployee.USERNAME, TerminalEmployee.EMPLOYEE_NUMBER)
            logger.info("Adopted employee {} as the shared terminal-device account", adoptable.id)
            return adoptable.id
        }

        val seeded = employees.insertDeviceAccount(TerminalEmployee.USERNAME, TerminalEmployee.EMPLOYEE_NUMBER)
        logger.info("Seeded the shared login-less terminal-device employee")
        return seeded
    }

    /**
     * One release-marker migration: the script that carries it and the release it describes.
     *
     * Internal, not private, so `ReleaseNotesSeededTest` can assert *which* scripts the filename
     * convention selects. The squashed schema groups are one regex character away from being
     * selected too, and running those would be far worse than not running anything.
     */
    internal data class ReleaseMarker(
        val script: String,
        val releaseVersion: String,
    )

    /**
     * The release-marker migrations on the classpath, oldest release first.
     *
     * Matching is by the [RELEASE_MARKER_PATTERN] filename convention rule 13 mandates, and it has
     * to be exact: `V77__release_core_features.sql`, `V78__release_fiscal_realignment.sql` and
     * `V79__release_tse_audit_terminal.sql` are the **squashed schema groups**, full of DDL, and
     * also start with `release_`. Replaying those on a fresh install would try to rebuild a schema
     * the baseline has already created. Requiring a `{major}_{minor}_{patch}` tail is what separates the
     * two, and it doubles as the `release_version` primary key the row will carry.
     */
    internal fun releaseMarkerScripts(): List<ReleaseMarker> =
        migrationScriptNames()
            .mapNotNull { name ->
                RELEASE_MARKER_PATTERN.matchEntire(name)?.let { match ->
                    ReleaseMarker(name, match.groupValues.drop(1).joinToString("."))
                }
            }.sortedWith(
                compareBy(
                    { it.releaseVersion.substringBefore('.').toInt() },
                    {
                        it.releaseVersion
                            .substringAfter('.')
                            .substringBefore('.')
                            .toInt()
                    },
                    { it.releaseVersion.substringAfterLast('.').toInt() },
                ),
            )

    /**
     * Every filename in the migration resource directory.
     *
     * Both branches are load-bearing. Development and the test suite read the directory off the
     * filesystem; the shipped server runs from a shadowJar, where the same resources are jar
     * entries and `File.list()` returns nothing at all — a `file:`-only implementation would seed
     * correctly on every developer machine and silently seed nothing in production, which is the
     * failure mode this whole function exists to fix.
     */
    private fun migrationScriptNames(): List<String> {
        val directory = BootSeeds::class.java.classLoader.getResource(MIGRATION_RESOURCE_DIR) ?: return emptyList()

        return when (directory.protocol) {
            "file" -> File(directory.toURI()).list()?.toList().orEmpty()
            "jar" ->
                (directory.openConnection() as JarURLConnection)
                    .apply { useCaches = false }
                    .jarFile
                    .use { jar ->
                        jar
                            .entries()
                            .asSequence()
                            .map { it.name }
                            .filter { it.startsWith("$MIGRATION_RESOURCE_DIR/") }
                            .map { it.substringAfterLast('/') }
                            .filter { it.isNotEmpty() }
                            .toList()
                    }
            else -> emptyList()
        }
    }

    /** Reads one migration script off the classpath, or null when it is not there. */
    private fun readMigrationScript(script: String): String? =
        BootSeeds::class.java.classLoader
            .getResourceAsStream("$MIGRATION_RESOURCE_DIR/$script")
            ?.use { it.readBytes().decodeToString() }

    /**
     * Applies the release-marker migrations' `changelog_release` INSERTs that a fresh install's baseline skipped (the
     * markers are data-only migrations, so a baselined install never runs them). The marker script is executed verbatim (no parameters, so the
     * `::jsonb` casts and the multi-statement body run as Flyway would run them), one write transaction per marker,
     * never fatal per marker. On SQLite the `'::jsonb` casts are stripped first ([ReleaseMarkerSql]).
     */
    private suspend fun seedReleaseNotes(engine: DatabaseEngine) {
        releaseMarkerScripts().forEach { marker ->
            try {
                engine.transactor.run(write = true) {
                    // The version is digits and dots by RELEASE_MARKER_PATTERN, so it is safe as a literal.
                    val exists =
                        engine.driver
                            .executeQuery(
                                null,
                                "SELECT 1 FROM changelog_release WHERE release_version = '${marker.releaseVersion}'",
                                { cursor -> QueryResult.Value(cursor.next().value) },
                                0,
                            ).value
                    if (exists) return@run
                    val sql = readMigrationScript(marker.script)
                    if (sql == null) {
                        logger.error("Release marker {} vanished from the classpath between scan and read", marker.script)
                        return@run
                    }
                    engine.driver.execute(null, ReleaseMarkerSql.forEngine(engine.kind, sql, marker.script), 0).value
                    logger.info("Seeded release notes for {} from {}", marker.releaseVersion, marker.script)
                }
            } catch (e: Exception) {
                logger.error(
                    "Could not seed release notes from {} — the What's new panel will be missing this release",
                    marker.script,
                    e,
                )
            }
        }
    }

    /** Copies legacy `document_invoice_metadata` into the normalized invoice model; idempotent, never fatal (ERROR log, legacy rows untouched). */
    private suspend fun backfillLegacyInvoices(engine: DatabaseEngine) {
        try {
            engine.transactor.run(write = true) {
                InvoiceBackfill(
                    InvoiceRecordRepositoryImpl(engine, systemClock),
                    DocumentRecordRepositoryImpl(engine, systemClock),
                ).run()
            }
        } catch (e: Exception) {
            logger.error("Legacy invoice backfill FAILED — startup continues and the legacy rows are untouched .", e)
        }
    }

    /** Derives creditors from the invoices just backfilled; deliberately its own transaction, idempotent, never fatal. */
    private suspend fun backfillSuppliers(engine: DatabaseEngine) {
        try {
            engine.transactor.run(write = true) {
                val invoices = InvoiceRecordRepositoryImpl(engine, systemClock)
                val partners = BusinessPartnerRepositoryImpl(engine, ::currentTimeStamp)
                val resolver = SupplierResolver(SupplierRepositoryImpl(engine, ::currentTimeStamp, partners), partners)
                SupplierBackfill(invoices, InvoiceSupplierAssignment(resolver, invoices)).run()
            }
        } catch (e: Exception) {
            logger.error("Supplier backfill FAILED — startup continues; the sweep is idempotent .", e)
        }
    }

    /** Back-fills `bank_statement.bank_account_id` for statements uploaded with the account unresolved; own transaction, never fatal. */
    private suspend fun resolveUnassignedStatements(engine: DatabaseEngine) {
        try {
            engine.transactor.run(write = true) {
                StatementAccountResolver(
                    BankAccountRepositoryImpl(engine, ::currentTimeStamp),
                    BankStatementRecordRepositoryImpl(engine, systemClock),
                ).resolveUnassigned()
            }
        } catch (e: Exception) {
            logger.error("Statement account resolution FAILED — startup continues; affected statements can be resolved again later.", e)
        }
    }

    /** Seeds the first bank account from the account `shop_info` holds inline; own transaction, idempotent, never fatal. */
    private suspend fun seedBankAccountFromShopInfo(engine: DatabaseEngine) {
        try {
            engine.transactor.run(write = true) {
                BankAccountSeeder(
                    BankAccountRepositoryImpl(engine, ::currentTimeStamp),
                    ShopInfoRepositoryImpl(engine),
                ).run()
            }
        } catch (e: Exception) {
            logger.error("Bank account seed from shop_info FAILED — startup continues; the seed is idempotent.", e)
        }
    }
}
