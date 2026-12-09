package org.example.project.features.pfand.domain.models

import org.example.project.money.Decimal

/** The editable fields of a Pfand type; an update writes all of them. */
data class PfandTypeChange(
    val name: String,
    val depositValue: Decimal,
    val vatClass: String,
    val isActive: Boolean,
)
