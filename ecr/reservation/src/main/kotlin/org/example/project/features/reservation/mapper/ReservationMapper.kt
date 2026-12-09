package org.example.project.features.reservation.mapper

import org.example.project.core.domain.dto.reservation.ReservationDto
import org.example.project.features.customer.domain.models.CustomerRecord
import org.example.project.features.reservation.domain.models.ReservationRecord

/** The response of [this] reservation; [customer], [createdByName] and [tableAssignments] are loaded by the caller. */
fun ReservationRecord.toResponse(
    customer: CustomerRecord?,
    createdByName: String,
    tableAssignments: List<ReservationDto.AssignmentDto>,
): ReservationDto.ResponseDto =
    ReservationDto.ResponseDto(
        id = this.id,
        customerId = this.customerId?.toString(),
        customerName = customer?.let { "${it.firstName} ${it.lastName}".trim() },
        guestName = this.guestName,
        guestPhone = this.guestPhone,
        partySize = this.partySize,
        reservationDate = this.reservationDate.toString(),
        reservationTime = this.reservationTime.toString(),
        durationMinutes = this.durationMinutes,
        status = this.status,
        notes = this.notes,
        createdBy = this.createdBy.toString(),
        createdByName = createdByName,
        updatedBy = this.updatedBy?.toString(),
        createdAt = this.createdAt.toString(),
        updatedAt = this.updatedAt.toString(),
        tableGroups = this.tableGroups,
        maxTablesPerGroup = this.maxTablesPerGroup,
        locationPreference = this.locationPreference,
        tableAssignments = tableAssignments,
    )
