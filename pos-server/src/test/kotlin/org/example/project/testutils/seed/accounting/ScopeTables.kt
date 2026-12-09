package org.example.project.testutils.seed.accounting

import org.example.project.testutils.seed.TestDbScope

// The accounting fixtures on a `testDbApp` scope (step 5 S4i), for route tests that do not extend AccountingScopeTest.

/** Row access to the accounting tables of this scope's database. */
val TestDbScope.fx: AccountingTables get() = AccountingTables(engine)

/** The allocation fixtures of this scope's database. */
val TestDbScope.alloc: AllocationRows get() = AllocationRows(seed)
