package org.example.project.features.zBon.data.service

import kotlinx.datetime.LocalDateTime
import org.example.project.features.zBon.domain.models.ZBonRecord

/**
 * A closing's `zbon` row as [ZBonOpening.open] inserted it: [stored] as the database reads it back, and [endTime] and
 * [createdAt] as the clock gave them. The two pairs can differ in their last digits (PostgreSQL keeps microseconds);
 * the closing bounds its order and voucher windows by the clock's [endTime], and its reply carries the clock's
 * [createdAt], as base did from the closing it held in memory.
 */
data class OpenedZBon(
    val stored: ZBonRecord,
    val endTime: LocalDateTime,
    val createdAt: LocalDateTime,
)
