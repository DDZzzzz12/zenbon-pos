package org.example.project.features.partner.domain.models

import kotlinx.datetime.LocalDateTime

/** A `business_partner` row as plain data: the company both accounting roles point at. */
data class BusinessPartnerRecord(
    val id: Long,
    val shopId: Long,
    val name: String,
    val legalName: String?,
    val vatId: String?,
    val taxNumber: String?,
    val street: String?,
    val zip: String?,
    val city: String?,
    val country: String?,
    val email: String?,
    val phone: String?,
    val normalizedName: String,
    val mergedIntoPartnerId: Long?,
    val isActive: Boolean,
    val notes: String?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
)
