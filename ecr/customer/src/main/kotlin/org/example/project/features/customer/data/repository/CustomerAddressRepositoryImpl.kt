package org.example.project.features.customer.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.Customer_addresses
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.customer.domain.models.CustomerAddressRecord
import org.example.project.features.customer.domain.models.NewCustomerAddress
import org.example.project.features.customer.domain.repository.CustomerAddressRepository
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [CustomerAddressRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of queries (`CustomerAddress.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`/`updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class CustomerAddressRepositoryImpl(
    engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : CustomerAddressRepository {
    private val queries = EcrDatabases.create(engine.driver).customerAddressQueries

    override fun create(new: NewCustomerAddress): CustomerAddressRecord {
        val id = UUID.randomUUID()
        val stamp = now()
        queries.insert(
            address_id = id.toKotlinUuid(),
            customer_id = new.customerId.toKotlinUuid(),
            address_type = new.addressType,
            is_default = new.isDefault,
            street = new.street,
            house_number = new.houseNumber,
            apartment = new.apartment,
            postal_code = new.postalCode,
            city = new.city,
            state = new.state,
            country = new.country,
            additional_info = new.additionalInfo,
            latitude = new.latitude,
            longitude = new.longitude,
            created_at = stamp,
            updated_at = stamp,
        )
        return checkNotNull(queries.selectById(id.toKotlinUuid()).executeAsOneOrNull()?.toRecord()) {
            "Customer address $id vanished after its insert"
        }
    }

    override fun findById(id: UUID): CustomerAddressRecord? = queries.selectById(id.toKotlinUuid()).executeAsOneOrNull()?.toRecord()

    override fun findByIds(ids: Collection<UUID>): List<CustomerAddressRecord> =
        ids
            .distinct()
            .chunked(ID_CHUNK)
            .flatMap { chunk -> queries.selectByIds(chunk.map { it.toKotlinUuid() }).executeAsList() }
            .map { it.toRecord() }
            .sortedWith(compareBy({ it.createdAt }, { it.id }))

    override fun listByCustomer(
        customerId: UUID,
        addressType: String?,
    ): List<CustomerAddressRecord> = queries.selectByCustomer(customerId.toKotlinUuid(), addressType).executeAsList().map { it.toRecord() }

    override fun listAll(
        limit: Int,
        offset: Int,
    ): List<CustomerAddressRecord> = queries.selectAll(limit.toLong(), offset.toLong()).executeAsList().map { it.toRecord() }

    override fun clearDefaults(customerId: UUID): Int = queries.clearDefaults(customerId.toKotlinUuid()).value.toInt()

    private fun Customer_addresses.toRecord() =
        CustomerAddressRecord(
            id = address_id.toJavaUuid(),
            customerId = customer_id.toJavaUuid(),
            addressType = address_type,
            isDefault = is_default,
            street = street,
            houseNumber = house_number,
            apartment = apartment,
            postalCode = postal_code,
            city = city,
            state = state,
            country = country,
            additionalInfo = additional_info,
            latitude = latitude,
            longitude = longitude,
            createdAt = created_at,
            updatedAt = updated_at,
        )

    private companion object {
        /** Ids per `IN` list, well below every engine's bind-parameter limit. */
        const val ID_CHUNK = 500
    }
}
