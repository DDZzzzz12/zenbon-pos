package org.example.project.features.setup.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Vat
import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.money.Decimal
import org.slf4j.LoggerFactory

/**
 * [VatRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one
 * set of queries (`Vat.sq`). Never opens a transaction; the calling service owns it.
 */
class VatRepositoryImpl(
    engine: DatabaseEngine,
) : VatRepository {
    private companion object {
        /** The standard German rates [setStandardGermanRates] seeds, in the order it returns them. */
        val STANDARD_GERMAN_RATES =
            listOf(
                VatRecord("A", "STANDARD_19", Decimal.parse("0.19")),
                VatRecord("B", "REDUCED_7", Decimal.parse("0.07")),
                VatRecord("C", "ZERO", Decimal.ZERO),
            )
    }

    private val logger = LoggerFactory.getLogger(VatRepositoryImpl::class.java)
    private val queries = EcrDatabases.create(engine.driver).vatQueries

    override fun findAll(): List<VatRecord> = queries.selectAll().executeAsList().map { it.toRecord() }

    override fun findById(vatId: String): VatRecord? = queries.selectById(vatId).executeAsOneOrNull()?.toRecord()

    override fun findByVatClass(vatClass: String): VatRecord? = queries.selectByVatClass(vatClass).executeAsOneOrNull()?.toRecord()

    override fun exists(vatId: String): Boolean = queries.countById(vatId).executeAsOne() > 0

    override fun vatClassExists(vatClass: String): Boolean = queries.countByVatClass(vatClass).executeAsOne() > 0

    override fun canDelete(vatId: String): Boolean = queries.countReferencesToVat(vatId).executeAsOne() == 0L

    override fun count(): Long = queries.countAll().executeAsOne()

    override fun create(
        vatId: String,
        vatClass: String,
        vatRate: Decimal,
    ): VatRecord {
        queries.insert(id = vatId, vat_class = vatClass, vat_rate = vatRate)
        logger.info("VAT rate created: id={}, class={}", vatId, vatClass)
        return reread(vatId)
    }

    override fun update(
        vatId: String,
        vatClass: String?,
        vatRate: Decimal?,
    ): VatRecord? {
        if (!exists(vatId)) return null
        // SQLDelight types COALESCE(:vatRate, vat_rate) as the column's storage type (TEXT), not its AS type,
        // so the rate is encoded here, at the column scale, exactly as the adapter writes an insert.
        val rate = vatRate?.let(EcrDatabases.vat.vat_rateAdapter::encode)
        queries.update(vatClass = vatClass, vatRate = rate, id = vatId)
        logger.info("VAT rate updated: id={}", vatId)
        return reread(vatId)
    }

    override fun delete(vatId: String): Boolean {
        if (!exists(vatId)) return false
        queries.deleteById(vatId)
        logger.info("VAT rate deleted: id={}", vatId)
        return true
    }

    override fun setStandardGermanRates(): List<VatRecord> {
        val missing = STANDARD_GERMAN_RATES.filterNot { exists(it.id) }
        missing.forEach { create(it.id, it.vatClass, it.vatRate) }
        logger.debug("Standard German VAT rates: {} created", missing.size)
        return STANDARD_GERMAN_RATES.map { reread(it.id) }
    }

    override fun deleteAll() {
        queries.deleteAll()
    }

    private fun reread(vatId: String): VatRecord = checkNotNull(findById(vatId)) { "VAT rate $vatId vanished after its write" }

    private fun Vat.toRecord() = VatRecord(id = id, vatClass = vat_class, vatRate = vat_rate)
}
