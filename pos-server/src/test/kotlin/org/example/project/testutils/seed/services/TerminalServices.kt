package org.example.project.testutils.seed.services

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.features.terminal.data.repository.TerminalPairingCodeRepositoryImpl
import org.example.project.features.terminal.data.service.BrowserStationPolicy
import org.example.project.features.terminal.data.service.TerminalCapabilityResolver
import org.example.project.features.terminal.data.service.TerminalServiceImpl
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.fiscal
import java.lang.reflect.Proxy

// Terminal services built by hand on a TestDbScope (step 5 S4l), wired as the service tests built them over the engine
// (`testTerminalRepository`, `testTerminalPairingCodeRepository`, `testTerminalFiscalGateway`, `testTransactor`,
// `testOperationAuditor`): the same production classes and arguments, on the scope's engine.

/** `TerminalServiceImpl` over [tse] and [configManager] on the scope's engine. */
fun TestDbScope.terminalService(
    tse: TseAdminProvider = unusedTseAdminProvider(),
    configManager: IShopConfigurationManager = ShopConfigurationManager,
): TerminalServiceImpl {
    val repository = fiscal.terminalRepository()
    return TerminalServiceImpl(
        repository = repository,
        pairingCodeRepository = TerminalPairingCodeRepositoryImpl(engine),
        fiscalGateway = fiscal.terminalFiscalGateway(tse),
        configManager = configManager,
        capabilityResolver = TerminalCapabilityResolver(repository, engine.transactor),
        browserStationPolicy = BrowserStationPolicy(configManager),
        tx = engine.transactor,
        auditor = fiscal.operationAuditor(),
    )
}

/** A TSE admin port no call may reach: every method but `toString`/`hashCode`/`equals` throws. */
fun unusedTseAdminProvider(): TseAdminProvider =
    Proxy.newProxyInstance(TseAdminProvider::class.java.classLoader, arrayOf(TseAdminProvider::class.java)) { _, method, _ ->
        when (method.name) {
            "toString" -> "UnusedTseAdminProvider"
            "hashCode" -> 0
            "equals" -> false
            else -> throw UnsupportedOperationException("TseAdminProvider.${method.name} is not used here")
        }
    } as TseAdminProvider
