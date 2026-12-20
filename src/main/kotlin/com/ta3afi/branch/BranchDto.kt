package com.ta3afi.branch

import java.time.Instant
import java.util.UUID

data class BranchResponse(
    val id: UUID,
    val name: String,
    val address: String?,
    val phone: String?,
    val timezone: String,
    val currency: String,
    val updatedAt: Instant?,
)

fun Branch.toResponse() = BranchResponse(id!!, name, address, phone, timezone, currency, updatedAt)
