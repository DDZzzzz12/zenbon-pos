package org.example.project.db.adapters

import app.cash.sqldelight.ColumnAdapter
import org.example.project.money.Decimal

/**
 * [Decimal] stored as TEXT at a fixed column [scale]. Writing sets the value to the scale: it pads
 * shorter fractions and rounds longer ones HALF_UP, as PostgreSQL does when a `numeric` column takes
 * the value, and it does so before the text reaches either engine, so SQLite and PostgreSQL store the
 * same digits. Reading normalises to the scale (Postgres pads, SQLite does not) and never rounds: a
 * stored value with more fraction digits than the column allows is corrupt and is rejected.
 */
class DecimalTextAdapter(
    private val scale: Int,
) : ColumnAdapter<Decimal, String> {
    override fun decode(databaseValue: String): Decimal {
        val parsed = Decimal.parse(databaseValue)
        require(parsed.scale <= scale) { "Decimal '$databaseValue' has more than $scale fraction digits" }
        return parsed.setScale(scale)
    }

    override fun encode(value: Decimal): String = value.setScale(scale).toPlainString()
}
