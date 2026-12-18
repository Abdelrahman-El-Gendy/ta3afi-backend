package com.ta3afi.invites

import com.ta3afi.users.Role
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

data class CreateInvitationRequest(
    @field:NotBlank @field:Email @field:Size(max = 254) val email: String,
    /** DOCTOR or ASSISTANT only. */
    @field:NotNull val role: Role,
    /** Assistant invitations only: the doctor this assistant will be linked to once approved. */
    val assignedDoctorId: UUID? = null,
)

data class InvitationResponse(
    val id: UUID,
    val email: String,
    val role: Role,
    val assignedDoctorId: UUID?,
    val expiresAt: Instant,
    val status: String,
    val createdAt: Instant?,
)

/** The code is returned exactly once, here. Only its hash is stored. */
data class InvitationCreatedResponse(val invitation: InvitationResponse, val code: String)

fun Invitation.status(now: Instant = Instant.now()) = when {
    usedAt != null -> "USED"
    revokedAt != null -> "REVOKED"
    expiredAt != null || !expiresAt.isAfter(now) -> "EXPIRED"
    else -> "OPEN"
}

fun Invitation.toResponse() = InvitationResponse(id!!, email, role, assignedDoctorId, expiresAt, status(), createdAt)
