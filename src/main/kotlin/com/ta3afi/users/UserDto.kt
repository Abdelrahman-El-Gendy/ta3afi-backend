package com.ta3afi.users

import java.time.Instant
import java.util.UUID

data class UserResponse(
    val id: UUID,
    val branchId: UUID,
    val role: Role,
    val status: UserStatus,
    val email: String,
    val firstName: String,
    val lastName: String,
    val phone: String?,
    val preferredLocale: String,
    val emailVerifiedAt: Instant?,
    val updatedAt: Instant?,
)

fun User.toResponse() = UserResponse(
    id!!, branchId, role, status, email, firstName, lastName, phone, preferredLocale, emailVerifiedAt, updatedAt,
)
