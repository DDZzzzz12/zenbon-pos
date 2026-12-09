package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.ecr.db.ProductCategoryRepositoryImpl
import org.example.project.features.pfand.data.repository.PfandBackingProductRepositoryImpl
import org.example.project.features.pfand.data.repository.PfandTypeRepositoryImpl
import org.example.project.features.pfand.data.service.PfandTypeServiceImpl
import org.example.project.features.setup.data.repository.VatRepositoryImpl

/** The real Pfand type service over the engine, as the server wires it. */
fun testPfandTypeService(): PfandTypeServiceImpl {
    val engine = DatabaseFactory.engine()
    return PfandTypeServiceImpl(
        repository = PfandTypeRepositoryImpl(engine),
        backing = PfandBackingProductRepositoryImpl(engine, ProductCategoryRepositoryImpl(engine)),
        vats = VatRepositoryImpl(engine),
        tx = engine.transactor,
    )
}
