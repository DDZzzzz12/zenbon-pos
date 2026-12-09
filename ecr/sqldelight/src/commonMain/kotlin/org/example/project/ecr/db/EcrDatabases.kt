package org.example.project.ecr.db

import app.cash.sqldelight.db.SqlDriver
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.example.project.db.adapters.DecimalTextAdapter
import org.example.project.db.adapters.JsonTextAdapter
import org.example.project.db.adapters.LocalDateTextAdapter
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.db.adapters.UuidTextAdapter

/**
 * Builds an [EcrDatabase] with the column adapters its schema needs, for either engine's driver.
 *
 * SQLDelight adds a table's adapter to the generated constructor only once a query reads or writes that
 * table, and a column carries its `AS` type only from the slice whose queries first touch it. The
 * adapters are built here, compile-checked against the schema; [create] passes the ones the constructor
 * asks for, and each repository adds its table's adapter (`xxxAdapter = <val>`) when its query file
 * first uses the table. So far: product_category, vat, payment_type, pfand_type, customers, customer_addresses, reservations, reservation_rules, reservation_table_assignments,
 * opening_hours, opening_hours_override, print_job_history, card_terminal, card_transaction, card_settlement, product_extras,
 * choice_group, choice_group_option, product, product_choice_group, product_extras_assignment, favourite_product, promotion, bill_promotion,
 * voucher, voucher_redeem, r_table, table_session, room_element, t_order, t_order_item, item_extras, item_transfer, cancellation,
 * bill, bill_vat_detail, payment, zbon (the stub's end_time, for the statistics attribution).
 */
object EcrDatabases {
    /** Scale of `product_category.sort_position` (`numeric(8,5)`). */
    private const val SORT_POSITION_SCALE = 5

    /** Scale of `pfand_type.deposit_value` (`numeric(12,4)`). */
    private const val DEPOSIT_VALUE_SCALE = 4

    /** Scale of `customer_addresses.latitude`/`longitude` (`numeric(10,8)`/`numeric(11,8)`). */
    private const val COORDINATE_SCALE = 8

    /** Scale of `vat.vat_rate` (`numeric(5,4)`, a fraction: 0.19). */
    private const val VAT_RATE_SCALE = 4

    /**
     * Scale of the money columns (`numeric(19,4)`: `product.price`, `product_extras.price`, `choice_group_option.price_delta`,
     * `favourite_product.total_revenue`/`last_period_revenue`, `promotion.discount_value`, `bill_promotion.deducted_amount`,
     * `t_order.order_total`, `t_order_item.unit_price`/`final_price`, `item_extras.price_delta_snapshot`, the five `bill` amounts,
     * `bill_vat_detail.vat_amount`/`net_amount`/`total_amount`, `payment.amount`).
     */
    private const val MONEY_SCALE = 4

    /** Scale of `t_order_item.discount` (`numeric(4,2)`, the charged fraction: 0.85 = 15 % off). */
    private const val DISCOUNT_SCALE = 2

    /** Scale of the voucher money columns (`numeric(10,2)`: `voucher.original_value`/`remaining_value`, `voucher_redeem.redeem_amount`). */
    private const val VOUCHER_MONEY_SCALE = 2

    val productCategory =
        Product_category.Adapter(
            sort_positionAdapter = DecimalTextAdapter(SORT_POSITION_SCALE),
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val vat = Vat.Adapter(vat_rateAdapter = DecimalTextAdapter(VAT_RATE_SCALE))

    val paymentType = Payment_type.Adapter(updated_atAdapter = LocalDateTimeTextAdapter)

    val pfandType =
        Pfand_type.Adapter(
            deposit_valueAdapter = DecimalTextAdapter(DEPOSIT_VALUE_SCALE),
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val openingHours =
        Opening_hours.Adapter(
            open_timeAdapter = LocalTimeTextAdapter,
            close_timeAdapter = LocalTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val openingHoursOverride =
        Opening_hours_override.Adapter(
            override_dateAdapter = LocalDateTextAdapter,
            open_timeAdapter = LocalTimeTextAdapter,
            close_timeAdapter = LocalTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val locationTypes =
        Location_types.Adapter(
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val customers =
        Customers.Adapter(
            customer_idAdapter = UuidTextAdapter,
            last_purchase_atAdapter = LocalDateTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val customerAddresses =
        Customer_addresses.Adapter(
            address_idAdapter = UuidTextAdapter,
            customer_idAdapter = UuidTextAdapter,
            latitudeAdapter = DecimalTextAdapter(COORDINATE_SCALE),
            longitudeAdapter = DecimalTextAdapter(COORDINATE_SCALE),
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val reservations =
        Reservations.Adapter(
            customer_idAdapter = UuidTextAdapter,
            reservation_dateAdapter = LocalDateTextAdapter,
            reservation_timeAdapter = LocalTimeTextAdapter,
            created_byAdapter = UuidTextAdapter,
            updated_byAdapter = UuidTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val reservationTableAssignments =
        Reservation_table_assignments.Adapter(
            assigned_byAdapter = UuidTextAdapter,
            assigned_atAdapter = LocalDateTimeTextAdapter,
        )

    val reservationRules =
        Reservation_rules.Adapter(
            rule_dateAdapter = LocalDateTextAdapter,
            start_timeAdapter = LocalTimeTextAdapter,
            end_timeAdapter = LocalTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val printJobHistory = Print_job_history.Adapter(printed_atAdapter = LocalDateTimeTextAdapter)

    val cardTerminal =
        Card_terminal.Adapter(
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val cardTransaction =
        Card_transaction.Adapter(
            transaction_timeAdapter = LocalDateTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val cardSettlement =
        Card_settlement.Adapter(
            settlement_timeAdapter = LocalDateTimeTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val product =
        Product.Adapter(
            priceAdapter = DecimalTextAdapter(MONEY_SCALE),
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val productExtras =
        Product_extras.Adapter(
            priceAdapter = DecimalTextAdapter(MONEY_SCALE),
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val choiceGroup = Choice_group.Adapter(updated_atAdapter = LocalDateTimeTextAdapter)

    val choiceGroupOption =
        Choice_group_option.Adapter(
            price_deltaAdapter = DecimalTextAdapter(MONEY_SCALE),
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val productChoiceGroup = Product_choice_group.Adapter(updated_atAdapter = LocalDateTimeTextAdapter)

    val productExtrasAssignment = Product_extras_assignment.Adapter(updated_atAdapter = LocalDateTimeTextAdapter)

    val favouriteProduct =
        Favourite_product.Adapter(
            total_revenueAdapter = DecimalTextAdapter(MONEY_SCALE),
            last_period_revenueAdapter = DecimalTextAdapter(MONEY_SCALE),
        )

    val promotion =
        Promotion.Adapter(
            discount_valueAdapter = DecimalTextAdapter(MONEY_SCALE),
            valid_fromAdapter = LocalDateTimeTextAdapter,
            valid_untilAdapter = LocalDateTimeTextAdapter,
            created_byAdapter = UuidTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    val billPromotion =
        Bill_promotion.Adapter(
            deducted_amountAdapter = DecimalTextAdapter(MONEY_SCALE),
            applied_byAdapter = UuidTextAdapter,
            applied_atAdapter = LocalDateTimeTextAdapter,
        )

    val bill =
        Bill.Adapter(
            employee_idAdapter = UuidTextAdapter,
            bill_amountAdapter = DecimalTextAdapter(MONEY_SCALE),
            discount_amountAdapter = DecimalTextAdapter(MONEY_SCALE),
            promotion_amountAdapter = DecimalTextAdapter(MONEY_SCALE),
            paid_amountAdapter = DecimalTextAdapter(MONEY_SCALE),
            tipsAdapter = DecimalTextAdapter(MONEY_SCALE),
            start_timeAdapter = LocalDateTimeTextAdapter,
            end_timeAdapter = LocalDateTimeTextAdapter,
        )

    val billVatDetail =
        Bill_vat_detail.Adapter(
            vat_amountAdapter = DecimalTextAdapter(MONEY_SCALE),
            net_amountAdapter = DecimalTextAdapter(MONEY_SCALE),
            total_amountAdapter = DecimalTextAdapter(MONEY_SCALE),
        )

    val payment =
        Payment.Adapter(
            amountAdapter = DecimalTextAdapter(MONEY_SCALE),
            payment_timeAdapter = LocalDateTimeTextAdapter,
            refund_timeAdapter = LocalDateTimeTextAdapter,
        )

    val voucher =
        Voucher.Adapter(
            original_valueAdapter = DecimalTextAdapter(VOUCHER_MONEY_SCALE),
            remaining_valueAdapter = DecimalTextAdapter(VOUCHER_MONEY_SCALE),
            created_atAdapter = LocalDateTimeTextAdapter,
            fully_redeemed_atAdapter = LocalDateTimeTextAdapter,
            invalidated_atAdapter = LocalDateTimeTextAdapter,
        )

    val voucherRedeem =
        Voucher_redeem.Adapter(
            redeem_amountAdapter = DecimalTextAdapter(VOUCHER_MONEY_SCALE),
            redeemed_atAdapter = LocalDateTimeTextAdapter,
        )

    val rTable = R_table.Adapter(created_atAdapter = LocalDateTimeTextAdapter)

    val tableSession =
        Table_session.Adapter(
            employee_idAdapter = UuidTextAdapter,
            start_timeAdapter = LocalDateTimeTextAdapter,
            end_timeAdapter = LocalDateTimeTextAdapter,
            customer_idAdapter = UuidTextAdapter,
            delivery_address_idAdapter = UuidTextAdapter,
        )

    val roomElement =
        Room_element.Adapter(
            created_atAdapter = LocalDateTimeTextAdapter,
            updated_atAdapter = LocalDateTimeTextAdapter,
        )

    val order =
        T_order.Adapter(
            employee_idAdapter = UuidTextAdapter,
            order_timeAdapter = LocalDateTimeTextAdapter,
            order_totalAdapter = DecimalTextAdapter(MONEY_SCALE),
        )

    val orderItem =
        T_order_item.Adapter(
            unit_priceAdapter = DecimalTextAdapter(MONEY_SCALE),
            final_priceAdapter = DecimalTextAdapter(MONEY_SCALE),
            discountAdapter = DecimalTextAdapter(DISCOUNT_SCALE),
        )

    val itemExtras = Item_extras.Adapter(price_delta_snapshotAdapter = DecimalTextAdapter(MONEY_SCALE))

    /** `order_item_ids` is compact JSON (`[1,2]`); the adapter also reads PostgreSQL's `jsonb` spelling (`[1, 2]`). */
    val itemTransfer =
        Item_transfer.Adapter(
            order_item_idsAdapter = JsonTextAdapter(ListSerializer(Long.serializer()), Json),
            employee_idAdapter = UuidTextAdapter,
            transfer_timeAdapter = LocalDateTimeTextAdapter,
        )

    val cancellation =
        Cancellation.Adapter(
            user_mapping_idAdapter = UuidTextAdapter,
            created_atAdapter = LocalDateTimeTextAdapter,
        )

    /** The `zbon` stub's `end_time`, which the statistics window attributes a bill by. */
    val zbon = Zbon.Adapter(end_timeAdapter = LocalDateTimeTextAdapter)

    fun create(driver: SqlDriver): EcrDatabase =
        EcrDatabase(
            driver = driver,
            product_categoryAdapter = productCategory,
            vatAdapter = vat,
            payment_typeAdapter = paymentType,
            pfand_typeAdapter = pfandType,
            location_typesAdapter = locationTypes,
            opening_hoursAdapter = openingHours,
            opening_hours_overrideAdapter = openingHoursOverride,
            customersAdapter = customers,
            customer_addressesAdapter = customerAddresses,
            reservationsAdapter = reservations,
            reservation_rulesAdapter = reservationRules,
            reservation_table_assignmentsAdapter = reservationTableAssignments,
            print_job_historyAdapter = printJobHistory,
            card_terminalAdapter = cardTerminal,
            card_transactionAdapter = cardTransaction,
            card_settlementAdapter = cardSettlement,
            productAdapter = product,
            product_extrasAdapter = productExtras,
            choice_groupAdapter = choiceGroup,
            choice_group_optionAdapter = choiceGroupOption,
            product_choice_groupAdapter = productChoiceGroup,
            product_extras_assignmentAdapter = productExtrasAssignment,
            favourite_productAdapter = favouriteProduct,
            promotionAdapter = promotion,
            bill_promotionAdapter = billPromotion,
            voucherAdapter = voucher,
            voucher_redeemAdapter = voucherRedeem,
            room_elementAdapter = roomElement,
            r_tableAdapter = rTable,
            table_sessionAdapter = tableSession,
            t_orderAdapter = order,
            t_order_itemAdapter = orderItem,
            item_extrasAdapter = itemExtras,
            item_transferAdapter = itemTransfer,
            cancellationAdapter = cancellation,
            billAdapter = bill,
            bill_vat_detailAdapter = billVatDetail,
            paymentAdapter = payment,
            zbonAdapter = zbon,
        )
}
