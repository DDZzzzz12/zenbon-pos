package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.promotion.data.repository.PromotionRepositoryImpl
import org.example.project.features.voucher.data.repository.VoucherRedeemRepositoryImpl
import org.example.project.features.voucher.data.repository.VoucherRepositoryImpl
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.utils.formatter.currentTimeStamp

/** The real promotion repository over the engine, as the server wires it. */
fun testPromotionRepository(): PromotionRepositoryImpl = PromotionRepositoryImpl(DatabaseFactory.engine())

/** The real voucher repository over the engine, as the server wires it. */
fun testVoucherRepository(): VoucherRepositoryImpl = VoucherRepositoryImpl(DatabaseFactory.engine())

/** The real voucher-redemption repository over the engine, as the server wires it. */
fun testVoucherRedeemRepository(): VoucherRedeemRepositoryImpl = VoucherRedeemRepositoryImpl(DatabaseFactory.engine())

/** The real voucher ledger over the engine, as the server wires it. */
fun testVoucherLedger(): VoucherLedger = VoucherLedger(testVoucherRepository(), testVoucherRedeemRepository(), ::currentTimeStamp)
