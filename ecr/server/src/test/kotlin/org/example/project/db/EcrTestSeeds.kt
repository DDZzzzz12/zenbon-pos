package org.example.project.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.datetime.LocalDateTime
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Raw-SQL rows for the ecr contract tests, the same SQL on SQLite and PostgreSQL: each insert fills every
 * NOT NULL column without a default (unique columns get a fresh value) and returns the new row's key.
 * Run them inside a write transaction of the engine that owns [SqlDriver], as the contracts do.
 */
object EcrTestSeeds {
    private val seq = AtomicLong()

    private const val TIMESTAMP = "2030-01-01T00:00:00.000000"

    /** A `shop_info` stub row with an explicit [id]. */
    fun shop(
        driver: SqlDriver,
        id: Long = 1,
    ): Long {
        driver.execute(null, "INSERT INTO shop_info(shop_id) VALUES (?)", 1) { bindLong(0, id) }
        return id
    }

    /** A `zbon` stub row; returns its id. */
    fun zbon(driver: SqlDriver): Long {
        val id = seq.incrementAndGet().toLong()
        driver.execute(null, "INSERT INTO zbon(zbon_id, end_time) VALUES (?, ?)", 2) {
            bindLong(0, id)
            bindString(1, TIMESTAMP)
        }
        return id
    }

    /** A `tax_group` stub row (a closing's VAT total) on the existing `vat` row [vatId]; returns its id. */
    fun taxGroup(
        driver: SqlDriver,
        vatId: String,
    ): Long {
        driver.execute(null, "INSERT INTO tax_group(vat_id) VALUES (?)", 1) { bindString(0, vatId) }
        return maxId(driver, "tax_group", "id")
    }

    /** An `employees` stub row with the given [id]. */
    fun employee(
        driver: SqlDriver,
        id: UUID,
    ): UUID {
        driver.execute(null, "INSERT INTO employees(employee_id, username, employee_number) VALUES (?, ?, ?)", 3) {
            bindString(0, id.toString())
            bindString(1, "user-$id")
            bindString(2, "E-${id.toString().take(8)}")
        }
        return id
    }

    /** A `customers` row with the given [number] (first and last name derived from it); returns its id. */
    fun customer(
        driver: SqlDriver,
        number: String = "C${seq.incrementAndGet()}",
    ): UUID {
        val id = UUID.randomUUID()
        driver.execute(
            null,
            "INSERT INTO customers(customer_id, customer_number, first_name, last_name, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            6,
        ) {
            bindString(0, id.toString())
            bindString(1, number)
            bindString(2, "First $number")
            bindString(3, "Last $number")
            bindString(4, TIMESTAMP)
            bindString(5, TIMESTAMP)
        }
        return id
    }

    /** A `vat` row with an explicit [id]; [rate] is the stored text (a fraction at scale 4). */
    fun vat(
        driver: SqlDriver,
        id: String,
        vatClass: String = "CLASS_$id",
        rate: String = "0.1900",
    ): String {
        driver.execute(null, "INSERT INTO vat(id, vat_class, vat_rate) VALUES (?, ?, ?)", 3) {
            bindString(0, id)
            bindString(1, vatClass)
            bindString(2, rate)
        }
        return id
    }

    /** A `location_types` row named "Location <n>" in all three languages; returns its id. */
    fun locationType(
        driver: SqlDriver,
        isVirtual: Boolean = false,
        isTakeaway: Boolean = false,
    ): Long {
        val name = "Location ${seq.incrementAndGet()}"
        driver.execute(
            null,
            "INSERT INTO location_types(\"name\", english_name, chinese_name, is_virtual, is_takeaway, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            7,
        ) {
            bindString(0, name)
            bindString(1, name)
            bindString(2, name)
            bindBoolean(3, isVirtual)
            bindBoolean(4, isTakeaway)
            bindString(5, TIMESTAMP)
            bindString(6, TIMESTAMP)
        }
        return maxId(driver, "location_types", "id")
    }

    /** An `r_table` row; [number] must be unique. Returns its id. */
    fun rTable(
        driver: SqlDriver,
        locationTypeId: Long,
        number: String = "T${seq.incrementAndGet()}",
        status: String = "FREE",
        currentSessionId: Long? = null,
        isActive: Boolean = true,
        isSystem: Boolean = false,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO r_table(table_number, location_type_id, table_status, current_table_session_id, is_active, is_system, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            7,
        ) {
            bindString(0, number)
            bindLong(1, locationTypeId)
            bindString(2, status)
            bindLong(3, currentSessionId)
            bindBoolean(4, isActive)
            bindBoolean(5, isSystem)
            bindString(6, TIMESTAMP)
        }
        return maxId(driver, "r_table", "table_id")
    }

    /** Points table [tableId] at session [sessionId] (`current_table_session_id`; null clears it). */
    fun setCurrentSession(
        driver: SqlDriver,
        tableId: Long,
        sessionId: Long?,
    ) {
        driver.execute(null, "UPDATE r_table SET current_table_session_id = ? WHERE table_id = ?", 2) {
            bindLong(0, sessionId)
            bindLong(1, tableId)
        }
    }

    fun tableSession(
        driver: SqlDriver,
        tableId: Long,
        employeeId: UUID,
    ): Long {
        driver.execute(null, "INSERT INTO table_session(table_id, employee_id, start_time) VALUES (?, ?, ?)", 3) {
            bindLong(0, tableId)
            bindString(1, employeeId.toString())
            bindString(2, TIMESTAMP)
        }
        return maxId(driver, "table_session", "table_session_id")
    }

    fun productCategory(driver: SqlDriver): Long {
        driver.execute(null, "INSERT INTO product_category(\"name\", sort_position, updated_at) VALUES (?, ?, ?)", 3) {
            bindString(0, "Category ${seq.incrementAndGet()}")
            bindString(1, "1.00000")
            bindString(2, TIMESTAMP)
        }
        return maxId(driver, "product_category", "id")
    }

    fun product(
        driver: SqlDriver,
        categoryId: Long,
    ): Long {
        val number = "P${seq.incrementAndGet()}"
        driver.execute(
            null,
            "INSERT INTO product(product_number, \"name\", price, category_id, product_type, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            6,
        ) {
            bindString(0, number)
            bindString(1, number)
            bindString(2, "1.0000")
            bindLong(3, categoryId)
            bindString(4, "FOOD")
            bindString(5, TIMESTAMP)
        }
        return maxId(driver, "product", "id")
    }

    /** An active `pfand_type` row named "Pfand <n>" (deposit 0.2500) in VAT class [vatClass]; returns its id. */
    fun pfandType(
        driver: SqlDriver,
        vatClass: String = "A",
    ): Long {
        driver.execute(
            null,
            "INSERT INTO pfand_type(\"name\", deposit_value, vat_class, is_active, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            6,
        ) {
            bindString(0, "Pfand ${seq.incrementAndGet()}")
            bindString(1, "0.2500")
            bindString(2, vatClass)
            bindBoolean(3, true)
            bindString(4, TIMESTAMP)
            bindString(5, TIMESTAMP)
        }
        return maxId(driver, "pfand_type", "id")
    }

    /** A product-scoped `promotion` on [targetProductId], created by a fresh `employees` stub; returns its id. */
    fun promotion(
        driver: SqlDriver,
        targetProductId: Long,
    ): Long {
        val creator = employee(driver, UUID.randomUUID())
        driver.execute(
            null,
            "INSERT INTO promotion(\"name\", discount_type, discount_value, scope, target_product_id, is_multi_use, combinable, " +
                "valid_from, is_active, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            11,
        ) {
            bindString(0, "Promotion ${seq.incrementAndGet()}")
            bindString(1, "PERCENTAGE")
            bindString(2, "10.0000")
            bindString(3, "PRODUCT")
            bindLong(4, targetProductId)
            bindBoolean(5, false)
            bindBoolean(6, true)
            bindString(7, TIMESTAMP)
            bindBoolean(8, true)
            bindString(9, creator.toString())
            bindString(10, TIMESTAMP)
        }
        return maxId(driver, "promotion", "id")
    }

    /**
     * An order line on [sessionId] (OPEN unless [itemStatus], an `ItemStatus` name, says otherwise); the `vat`
     * row [vatId] must exist. [unitPrice] and [finalPrice] are the stored text (scale 4), [discount] too
     * (scale 2). [ordersId], [billId] and [duplicatedFromBillId] link it to an order, the bill it was paid on and
     * the bill it was copied from.
     */
    fun orderItem(
        driver: SqlDriver,
        sessionId: Long,
        productId: Long,
        vatId: String,
        ordersId: Long? = null,
        billId: Long? = null,
        duplicatedFromBillId: Long? = null,
        finalPrice: String = "0.0000",
        itemStatus: String = "OPEN",
        unitPrice: String = "1.0000",
        discount: String = "1.00",
        customPrice: Boolean = false,
        takeAway: Boolean = false,
        transferred: Boolean = false,
        sideNotes: String? = null,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO t_order_item(table_session_id, product_id, unit_price, item_status, vat_id, take_away, orders_id, bill_id, " +
                "duplicated_from_bill_id, final_price, discount, custom_price, transferred, side_notes) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            14,
        ) {
            bindLong(0, sessionId)
            bindLong(1, productId)
            bindString(2, unitPrice)
            bindString(3, itemStatus)
            bindString(4, vatId)
            bindBoolean(5, takeAway)
            bindLong(6, ordersId)
            bindLong(7, billId)
            bindLong(8, duplicatedFromBillId)
            bindString(9, finalPrice)
            bindString(10, discount)
            bindBoolean(11, customPrice)
            bindBoolean(12, transferred)
            bindString(13, sideNotes)
        }
        return maxId(driver, "t_order_item", "id")
    }

    /**
     * An option captured on order line [orderItemId]; [priceDelta] is the stored text (scale 4). [productExtrasId]
     * and [groupId] must name existing rows when set. Returns its id.
     */
    fun itemExtra(
        driver: SqlDriver,
        orderItemId: Long,
        optionName: String,
        priceDelta: String = "0.0000",
        groupName: String? = null,
        quantity: Int = 1,
        productExtrasId: Long? = null,
        groupId: Long? = null,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO item_extras(order_item_id, product_extras_id, option_name_snapshot, price_delta_snapshot, group_name_snapshot, " +
                "quantity, group_id) VALUES (?, ?, ?, ?, ?, ?, ?)",
            7,
        ) {
            bindLong(0, orderItemId)
            bindLong(1, productExtrasId)
            bindString(2, optionName)
            bindString(3, priceDelta)
            bindString(4, groupName)
            bindLong(5, quantity.toLong())
            bindLong(6, groupId)
        }
        return maxId(driver, "item_extras", "id")
    }

    /**
     * A `cancellation` of order line [orderItemId] by [employeeId] (both must exist) at [createdAt], as the
     * adapter writes it. Returns its id.
     */
    fun cancellation(
        driver: SqlDriver,
        orderItemId: Long,
        employeeId: UUID,
        createdAt: LocalDateTime,
        isTraining: Boolean = false,
        reason: String? = null,
        batchId: String? = null,
        tseSigningStatus: String = "PENDING",
    ): Long {
        driver.execute(
            null,
            "INSERT INTO cancellation(order_item_id, reason, user_mapping_id, created_at, tse_signing_status, is_training, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            7,
        ) {
            bindLong(0, orderItemId)
            bindString(1, reason)
            bindString(2, employeeId.toString())
            bindString(3, LocalDateTimeTextAdapter.encode(createdAt))
            bindString(4, tseSigningStatus)
            bindBoolean(5, isTraining)
            bindString(6, batchId)
        }
        return maxId(driver, "cancellation", "id")
    }

    /**
     * An `item_transfer` by [employeeId] from session [fromSessionId] to [toSessionId] at [transferTime].
     * [itemIdsJson] is the `order_item_ids` text (`[1,2]`); [legacyItemId] the pre-list `order_item_id`.
     * Returns its id.
     */
    fun itemTransfer(
        driver: SqlDriver,
        employeeId: UUID,
        fromSessionId: Long,
        toSessionId: Long,
        transferTime: LocalDateTime,
        itemIdsJson: String? = null,
        legacyItemId: Long? = null,
        reason: String? = null,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO item_transfer(order_item_id, order_item_ids, employee_id, from_table_id, to_table_id, transfer_time, reason) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            7,
        ) {
            bindLong(0, legacyItemId)
            bindString(1, itemIdsJson)
            bindString(2, employeeId.toString())
            bindLong(3, fromSessionId)
            bindLong(4, toSessionId)
            bindString(5, LocalDateTimeTextAdapter.encode(transferTime))
            bindString(6, reason)
        }
        return maxId(driver, "item_transfer", "id")
    }

    /**
     * A `t_order` on [sessionId] by [employeeId] (both must exist) numbered [orderNumber] (fresh unless given),
     * in [status] (an `OrderStatus` name) with [total] (stored text, scale 4); returns its id.
     */
    fun order(
        driver: SqlDriver,
        sessionId: Long,
        employeeId: UUID,
        orderNumber: String = "O${seq.incrementAndGet()}",
        status: String = "CONFIRMED",
        total: String = "0.0000",
    ): Long {
        driver.execute(
            null,
            "INSERT INTO t_order(order_number, employee_id, table_session_id, order_status, order_time, order_total) VALUES (?, ?, ?, ?, ?, ?)",
            6,
        ) {
            bindString(0, orderNumber)
            bindString(1, employeeId.toString())
            bindLong(2, sessionId)
            bindString(3, status)
            bindString(4, TIMESTAMP)
            bindString(5, total)
        }
        return maxId(driver, "t_order", "id")
    }

    /**
     * A `voucher` sold on [orderItemId]; [original] and [remaining] are the stored text (scale 2), the
     * timestamps go in as the adapter writes them. Returns its id.
     */
    fun voucher(
        driver: SqlDriver,
        orderItemId: Long,
        number: String,
        original: String,
        remaining: String,
        createdAt: LocalDateTime,
        status: String = "ACTIVE",
        fullyRedeemedAt: LocalDateTime? = null,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO voucher(order_item_id, voucher_number, original_value, remaining_value, created_at, fully_redeemed_at, status) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            7,
        ) {
            bindLong(0, orderItemId)
            bindString(1, number)
            bindString(2, original)
            bindString(3, remaining)
            bindString(4, LocalDateTimeTextAdapter.encode(createdAt))
            bindString(5, fullyRedeemedAt?.let(LocalDateTimeTextAdapter::encode))
            bindString(6, status)
        }
        return maxId(driver, "voucher", "id")
    }

    /**
     * An INTERNAL `voucher_redeem` of [amount] (stored text) on the existing [paymentId]; a null [voucherId]
     * is a legacy redemption without a voucher row. Its number is the voucher's, or "LEGACY". Returns its id.
     */
    fun voucherRedeem(
        driver: SqlDriver,
        voucherId: Long?,
        paymentId: Long,
        amount: String,
        redeemedAt: LocalDateTime,
        reversedByBillId: Long? = null,
    ): Long {
        val number =
            voucherId?.let { id ->
                driver
                    .executeQuery(null, "SELECT voucher_number FROM voucher WHERE id = ?", { cursor ->
                        cursor.next()
                        QueryResult.Value(requireNotNull(cursor.getString(0)) { "voucher $id is missing" })
                    }, 1) { bindLong(0, id) }
                    .value
            } ?: "LEGACY"
        driver.execute(
            null,
            "INSERT INTO voucher_redeem(voucher_id, payment_id, redeem_amount, redeemed_at, voucher_type, voucher_number, reversed_by_bill_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            7,
        ) {
            bindLong(0, voucherId)
            bindLong(1, paymentId)
            bindString(2, amount)
            bindString(3, LocalDateTimeTextAdapter.encode(redeemedAt))
            bindString(4, "INTERNAL")
            bindString(5, number)
            bindLong(6, reversedByBillId)
        }
        return maxId(driver, "voucher_redeem", "id")
    }

    fun roomElement(
        driver: SqlDriver,
        locationTypeId: Long,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO room_element(element_type, position_x, position_y, width, height, location_type_id, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            8,
        ) {
            bindString(0, "WALL")
            bindDouble(1, 0.0)
            bindDouble(2, 0.0)
            bindDouble(3, 1.0)
            bindDouble(4, 1.0)
            bindLong(5, locationTypeId)
            bindString(6, TIMESTAMP)
            bindString(7, TIMESTAMP)
        }
        return maxId(driver, "room_element", "element_id")
    }

    /** An idle, active, disconnected `card_terminal` row on the existing shop [shopId]; returns its id. */
    fun cardTerminal(
        driver: SqlDriver,
        shopId: Long,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO card_terminal(\"name\", host, port, password, is_active, is_connected, is_busy, shop_info_id, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            10,
        ) {
            bindString(0, "Terminal ${seq.incrementAndGet()}")
            bindString(1, "10.0.0.9")
            bindLong(2, 20007)
            bindString(3, "000000")
            bindBoolean(4, true)
            bindBoolean(5, false)
            bindBoolean(6, false)
            bindLong(7, shopId)
            bindString(8, TIMESTAMP)
            bindString(9, TIMESTAMP)
        }
        return maxId(driver, "card_terminal", "id")
    }

    /**
     * A closed `bill` on [sessionId] by [employeeId] (both must exist), numbered [number] (fresh unless given). The
     * amounts are the stored text (scale 4); [endTime] goes in as the adapter writes it. Returns its id.
     */
    fun bill(
        driver: SqlDriver,
        sessionId: Long,
        employeeId: UUID,
        number: String = "B${seq.incrementAndGet()}",
        billAmount: String = "10.0000",
        paidAmount: String = "10.0000",
        tips: String = "0.0000",
        tipRecipient: String = "EMPLOYEE",
        endTime: LocalDateTime? = null,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO bill(employee_id, tip_recipient, table_session, bill_number, bill_amount, discount_amount, promotion_amount, " +
                "paid_amount, tips, start_time, end_time, tse_signing_status, is_training) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            13,
        ) {
            bindString(0, employeeId.toString())
            bindString(1, tipRecipient)
            bindLong(2, sessionId)
            bindString(3, number)
            bindString(4, billAmount)
            bindString(5, "0.0000")
            bindString(6, "0.0000")
            bindString(7, paidAmount)
            bindString(8, tips)
            bindString(9, TIMESTAMP)
            bindString(10, endTime?.let(LocalDateTimeTextAdapter::encode) ?: TIMESTAMP)
            bindString(11, "PENDING")
            bindBoolean(12, false)
        }
        return maxId(driver, "bill", "id")
    }

    /**
     * A `payment` of [billId] with the existing payment type [paymentTypeId] ([amount] the stored text, scale 4; COMPLETED
     * unless [status], a `PaymentStatus` name, says otherwise); [refundedBillId] stamps the Storno Beleg that refunded it.
     * Returns its id.
     */
    fun payment(
        driver: SqlDriver,
        billId: Long,
        paymentTypeId: Long,
        amount: String = "10.0000",
        currency: String = "EUR",
        status: String = "COMPLETED",
        refundedBillId: Long? = null,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO payment(bill_id, payment_type_id, amount, payment_status, payment_time, currency, creates_receivable, refunded_bill_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            8,
        ) {
            bindLong(0, billId)
            bindLong(1, paymentTypeId)
            bindString(2, amount)
            bindString(3, status)
            bindString(4, TIMESTAMP)
            bindString(5, currency)
            bindBoolean(6, false)
            bindLong(7, refundedBillId)
        }
        return maxId(driver, "payment", "id")
    }

    /** An active `payment_type` named [name] with the given flags; returns its id. */
    fun paymentType(
        driver: SqlDriver,
        name: String = "Payment ${seq.incrementAndGet()}",
        isCash: Boolean = true,
        isVoucher: Boolean = false,
    ): Long {
        driver.execute(
            null,
            "INSERT INTO payment_type(\"name\", is_cash, is_voucher, creates_receivable, is_active, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            6,
        ) {
            bindString(0, name)
            bindBoolean(1, isCash)
            bindBoolean(2, isVoucher)
            bindBoolean(3, false)
            bindBoolean(4, true)
            bindString(5, TIMESTAMP)
        }
        return maxId(driver, "payment_type", "id")
    }

    /** A `bill_vat_detail` row of [billId] on the existing `vat` row [vatId]; the amounts are the stored text (scale 4). Returns its id. */
    fun vatDetail(
        driver: SqlDriver,
        billId: Long,
        vatId: String,
        total: String = "10.0000",
        net: String = "8.4034",
        vat: String = "1.5966",
    ): Long {
        driver.execute(
            null,
            "INSERT INTO bill_vat_detail(bill_id, vat_id, vat_amount, net_amount, total_amount) VALUES (?, ?, ?, ?, ?)",
            5,
        ) {
            bindLong(0, billId)
            bindString(1, vatId)
            bindString(2, vat)
            bindString(3, net)
            bindString(4, total)
        }
        return maxId(driver, "bill_vat_detail", "id")
    }

    /**
     * A `bill_promotion` row applying [promotionId] to [billId] for [deducted] (stored text) by [applier] (a fresh
     * `employees` stub unless given), on line [orderItemId] when item-specific; returns its id.
     */
    fun billPromotion(
        driver: SqlDriver,
        billId: Long,
        promotionId: Long,
        deducted: String,
        orderItemId: Long? = null,
        applier: UUID = employee(driver, UUID.randomUUID()),
    ): Long {
        driver.execute(
            null,
            "INSERT INTO bill_promotion(bill_id, promotion_id, deducted_amount, applied_by, applied_at, order_item_id) VALUES (?, ?, ?, ?, ?, ?)",
            6,
        ) {
            bindLong(0, billId)
            bindLong(1, promotionId)
            bindString(2, deducted)
            bindString(3, applier.toString())
            bindString(4, TIMESTAMP)
            bindLong(5, orderItemId)
        }
        return maxId(driver, "bill_promotion", "id")
    }

    /**
     * The highest key of [table]: the row just inserted, as long as the seeds run one insert at a time
     * (no RETURNING in shared SQL). Not for concurrency tests: a parallel insert into the same table can
     * make this return the other thread's key.
     */
    private fun maxId(
        driver: SqlDriver,
        table: String,
        column: String,
    ): Long =
        driver
            .executeQuery(null, "SELECT MAX($column) FROM $table", { cursor ->
                cursor.next()
                QueryResult.Value(requireNotNull(cursor.getLong(0)) { "$table is empty" })
            }, 0)
            .value
}
