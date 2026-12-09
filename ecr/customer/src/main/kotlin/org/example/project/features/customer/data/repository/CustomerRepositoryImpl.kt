package org.example.project.features.customer.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.Customers
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.customer.domain.models.CustomerRecord
import org.example.project.features.customer.domain.models.NewCustomer
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [CustomerRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one
 * set of queries (`Customer.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`/`updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class CustomerRepositoryImpl(
    engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : CustomerRepository {
    private val queries = EcrDatabases.create(engine.driver).customerQueries

    override fun create(new: NewCustomer): CustomerRecord {
        val id = UUID.randomUUID()
        val stamp = now()
        queries.insert(
            customer_id = id.toKotlinUuid(),
            customer_number = new.customerNumber,
            first_name = new.firstName,
            last_name = new.lastName,
            email = new.email,
            phone = new.phone,
            notes = new.notes,
            marketing_consent = new.marketingConsent,
            data_processing_consent = new.dataProcessingConsent,
            is_active = true,
            created_at = stamp,
            updated_at = stamp,
        )
        return checkNotNull(findById(id)) { "Customer $id vanished after its insert" }
    }

    override fun findById(id: UUID): CustomerRecord? = queries.selectById(id.toKotlinUuid()).executeAsOneOrNull()?.toRecord()

    override fun findByPhone(phone: String): CustomerRecord? = queries.selectByPhone(phone).executeAsOneOrNull()?.toRecord()

    override fun findByIds(ids: Collection<UUID>): List<CustomerRecord> =
        ids
            .distinct()
            .chunked(ID_CHUNK)
            .flatMap { chunk -> queries.selectByIds(chunk.map { it.toKotlinUuid() }).executeAsList() }
            .map { it.toRecord() }
            .sortedWith(compareBy({ it.createdAt }, { it.id }))

    override fun list(
        limit: Int,
        offset: Int,
        active: Boolean?,
        search: String?,
    ): List<CustomerRecord> =
        queries
            .list(
                allStatuses = active == null,
                active = active ?: true,
                searchPattern = search?.let { "%${it.lowercase()}%" },
                limit = limit.toLong(),
                offset = offset.toLong(),
            ).executeAsList()
            .map { it.toRecord() }

    override fun existsByCustomerNumber(customerNumber: String): Boolean = queries.countByCustomerNumber(customerNumber).executeAsOne() > 0

    override fun existsByEmail(email: String): Boolean = queries.countByEmail(email).executeAsOne() > 0

    override fun existsByPhone(phone: String): Boolean = queries.countByPhone(phone).executeAsOne() > 0

    private fun Customers.toRecord() =
        CustomerRecord(
            id = customer_id.toJavaUuid(),
            customerNumber = customer_number,
            firstName = first_name,
            lastName = last_name,
            email = email,
            phone = phone,
            notes = notes,
            marketingConsent = marketing_consent,
            dataProcessingConsent = data_processing_consent,
            lastPurchaseAt = last_purchase_at,
            isActive = is_active,
            createdAt = created_at,
            updatedAt = updated_at,
        )

    private companion object {
        /** Bind parameters per `IN` list, well under SQLite's variable limit. */
        const val ID_CHUNK = 500
    }
}
