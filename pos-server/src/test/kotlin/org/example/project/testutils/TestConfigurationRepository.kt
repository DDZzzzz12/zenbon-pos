package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.setup.data.repository.ConfigurationRepositoryImpl
import org.example.project.features.setup.domain.repository.ConfigurationContributor

/** The real configuration repository over the engine, as the server wires it. */
fun testConfigurationRepository(contributors: List<ConfigurationContributor> = emptyList()): ConfigurationRepositoryImpl =
    ConfigurationRepositoryImpl(DatabaseFactory.engine(), contributors)
