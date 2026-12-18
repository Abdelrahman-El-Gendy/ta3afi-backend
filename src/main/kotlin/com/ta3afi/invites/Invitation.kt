package com.ta3afi.invites

import com.ta3afi.common.persistence.BaseEntity
import com.ta3afi.users.Role
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "invitations")
class Invitation(
    @Column(name = "branch_id", nullable = false) var branchId: UUID,
    @Column(nullable = false) var email: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false) var role: Role,
    @Column(name = "assigned_doctor_id") var assignedDoctorId: UUID? = null,
    @Column(name = "code_hash", nullable = false) var codeHash: String,
    @Column(name = "expires_at", nullable = false) var expiresAt: Instant,
    @Column(name = "expired_at") var expiredAt: Instant? = null,
    @Column(name = "used_at") var usedAt: Instant? = null,
    @Column(name = "used_by_user_id") var usedByUserId: UUID? = null,
    @Column(name = "revoked_at") var revokedAt: Instant? = null,
    @Column(name = "revoked_by") var revokedBy: UUID? = null,
) : BaseEntity() {
    fun isOpen(now: Instant = Instant.now()) =
        usedAt == null && revokedAt == null && expiredAt == null && expiresAt.isAfter(now)
}

interface InvitationRepository : JpaRepository<Invitation, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findByCodeHash(codeHash: String): Invitation?

    fun findByIdAndBranchId(id: UUID, branchId: UUID): Invitation?

    fun findByUsedByUserId(userId: UUID): Invitation?

    fun findByBranchId(branchId: UUID, pageable: Pageable): Page<Invitation>

    fun existsByEmailIgnoreCaseAndUsedAtIsNullAndRevokedAtIsNullAndExpiredAtIsNull(email: String): Boolean

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query(
        "update Invitation i set i.expiredAt = :now where i.expiresAt < :now and i.expiredAt is null " +
            "and i.usedAt is null and i.revokedAt is null",
    )
    fun markExpired(now: Instant): Int
}
