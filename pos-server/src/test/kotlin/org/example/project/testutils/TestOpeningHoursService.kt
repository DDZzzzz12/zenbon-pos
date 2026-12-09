package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.openinghours.data.repository.OpeningHoursRepositoryImpl
import org.example.project.features.openinghours.data.service.OpeningHoursServiceImpl

/** The real opening-hours service over the engine, as the server wires it. */
fun testOpeningHoursService(): OpeningHoursServiceImpl {
    val engine = DatabaseFactory.engine()
    return OpeningHoursServiceImpl(
        repository = OpeningHoursRepositoryImpl(engine),
        shops = testShopInfoRepository(),
        tx = engine.transactor,
    )
}
