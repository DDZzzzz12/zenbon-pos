package org.example.project.features.pfand.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal

/** A row of `pfand_type`: a deposit type with its deposit value (scale 4) and VAT class. */
data class PfandTypeRecord(
    val id: Long,
    val name: String,
    val depositValue: Decimal,
    val vatClass: String,
    val isActive: Boolean,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
)
