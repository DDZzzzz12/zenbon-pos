package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.contract.data.repository.ContractRepositoryImpl
import org.example.project.utils.formatter.currentTimeStamp

/** The production [ContractRepositoryImpl] over the engine, for tests that run inside `transaction {}`. */
fun testContractRepository() = ContractRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp)
