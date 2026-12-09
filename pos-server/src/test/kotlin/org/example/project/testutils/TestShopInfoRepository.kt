package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.setup.data.repository.ShopInfoRepositoryImpl

/** The real shop-info repository over the engine, as the server wires it. */
fun testShopInfoRepository(): ShopInfoRepositoryImpl = ShopInfoRepositoryImpl(DatabaseFactory.engine())
