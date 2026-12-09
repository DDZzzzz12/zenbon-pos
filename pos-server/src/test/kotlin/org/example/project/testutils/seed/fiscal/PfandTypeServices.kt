package org.example.project.testutils.seed.fiscal

import org.example.project.features.pfand.data.service.PfandTypeServiceImpl
import org.example.project.testutils.seed.TestDbScope

/** `testutils.testPfandTypeService` on a [TestDbScope]: the real service over the scope's repositories and transactor. */
fun TestDbScope.pfandTypeService(): PfandTypeServiceImpl =
    PfandTypeServiceImpl(
        repository = seed.repository(),
        backing = seed.repository(),
        vats = seed.repository(),
        tx = engine.transactor,
    )
