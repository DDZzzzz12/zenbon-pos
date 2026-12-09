package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.order.data.repository.OrderRepositoryImpl
import org.example.project.features.tse.data.service.TseTerminalFiscalGateway
import org.example.project.features.tse.domain.provider.TseAdminProvider

/** A [TseTerminalFiscalGateway] over [tse] with the ecr bill and order repositories on the engine. */
fun testTerminalFiscalGateway(tse: TseAdminProvider): TseTerminalFiscalGateway =
    TseTerminalFiscalGateway(tse, BillRepositoryImpl(DatabaseFactory.engine()), OrderRepositoryImpl(DatabaseFactory.engine()), testKassenSources())
