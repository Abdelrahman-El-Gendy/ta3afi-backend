package com.ta3afi.users

import com.ta3afi.common.persistence.BaseEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

enum class Role { MANAGER, DOCTOR, ASSISTANT, PATIENT }

enum class UserStatus { PENDING, APPROVED, VERIFIED, DECLINED, SUSPENDED }

enum class Seniority { INTERN, JUNIOR, MID, SENIOR, CONSULTANT }

@Entity
@Table(name = "users")
class User(
    @Column(name = "branch_id", nullable = false)
    var branchId: UUID,
    @Enumerated(EnumType.STRING) @Column(nullable = false)
    var role: Role,
    @Enumerated(EnumType.STRING) @Column(nullable = false)
    var status: UserStatus,
    @Column(nullable = false)
    var email: String,
    @Column(name = "password_hash", nullable = false)
    var passwordHash: String,
    @Column(name = "first_name", nullable = false)
    var firstName: String,
    @Column(name = "last_name", nullable = false)
    var lastName: String,
    var phone: String? = null,
    @Column(name = "preferred_locale", nullable = false)
    var preferredLocale: String = "ar",
    @Column(name = "email_verified_at")
    var emailVerifiedAt: Instant? = null,
    @Column(name = "last_login_at")
    var lastLoginAt: Instant? = null,
    @Column(name = "failed_login_count", nullable = false)
    var failedLoginCount: Int = 0,
    @Column(name = "locked_until")
    var lockedUntil: Instant? = null,
    @Column(name = "deleted_at")
    var deletedAt: Instant? = null,
) : BaseEntity() {
    val isStaff get() = role == Role.DOCTOR || role == Role.ASSISTANT
    val fullName get() = "$firstName $lastName".trim()
}
