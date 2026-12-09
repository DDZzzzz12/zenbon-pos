package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.customer.data.repository.CustomerAddressRepositoryImpl
import org.example.project.features.customer.data.repository.CustomerRepositoryImpl

/** The real customer repository over the engine, as the server wires it. */
fun testCustomerRepository(): CustomerRepositoryImpl = CustomerRepositoryImpl(DatabaseFactory.engine())

/** The real customer-address repository over the engine, as the server wires it. */
fun testCustomerAddressRepository(): CustomerAddressRepositoryImpl = CustomerAddressRepositoryImpl(DatabaseFactory.engine())
