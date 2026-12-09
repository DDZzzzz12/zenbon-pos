package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.payment.data.repository.PaymentTypeRepositoryImpl

/** The real payment-type repository over the engine, as the server wires it. */
fun testPaymentTypeRepository(): PaymentTypeRepositoryImpl = PaymentTypeRepositoryImpl(DatabaseFactory.engine())
