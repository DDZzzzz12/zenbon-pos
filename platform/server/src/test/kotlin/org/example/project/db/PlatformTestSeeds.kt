package org.example.project.db

import app.cash.sqldelight.db.SqlDriver
import java.util.UUID

/** Timestamp the seeds stamp, in the LocalDateTimeTextAdapter form (valid TIMESTAMP text on Postgres too). */
private const val SEED_TIMESTAMP = "2026-11-05T10:00:00.000000"

/**
 * Inserts an `employees` row with raw SQL, independent of the code under test: every NOT NULL column
 * without a default is filled (a placeholder password hash, [role], fixed timestamps), the rest keep
 * their defaults. Call it inside a write transaction of the engine that owns [driver].
 */
fun insertEmployee(
    driver: SqlDriver,
    id: UUID,
    username: String,
    employeeNumber: String,
    role: String = "CASHIER",
) {
    driver.execute(
        null,
        "INSERT INTO employees (employee_id, username, password_hash, employee_number, role, created_at, updated_at) " +
            "VALUES (?, ?, 'seed-hash', ?, ?, '$SEED_TIMESTAMP', '$SEED_TIMESTAMP')",
        4,
    ) {
        bindString(0, id.toString())
        bindString(1, username)
        bindString(2, employeeNumber)
        bindString(3, role)
    }
}
