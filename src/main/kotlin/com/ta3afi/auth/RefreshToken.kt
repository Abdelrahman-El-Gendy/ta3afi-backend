package com.ta3afi.auth

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "refresh_tokens")
class RefreshToken(
    @Id var id: UUID = UUID.randomUUID(),
    @Column(name = "user_id", nullable = false) var userId: UUID,
    @Column(name = "family_id", nullable = false) var familyId: UUID,
    @Column(name = "token_hash", nullable = false) var tokenHash: String,
    @Column(name = "expires_at", nullable = false) var expiresAt: Instant,
    @Column(name = "revoked_at") var revokedAt: Instant? = null,
    @Column(name = "replaced_by_id") var replacedById: UUID? = null,
    @Column(name = "device_name") var deviceName: String? = null,
    @Column(name = "created_at", nullable = false, updatable = false) var createdAt: Instant = Instant.now(),
)

interface RefreshTokenRepository : JpaRepository<RefreshToken, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findByTokenHash(tokenHash: String): RefreshToken?

    @Modifying
    @Query("update RefreshToken t set t.revokedAt = :now where t.familyId = :family and t.revokedAt is null")
    fun revokeFamily(family: UUID, now: Instant): Int

    @Modifying
    @Query("update RefreshToken t set t.revokedAt = :now where t.userId = :userId and t.revokedAt is null")
    fun revokeAllForUser(userId: UUID, now: Instant): Int

    /**
     * Cleanup, step 1: replaced_by_id is a self reference (old row -> its successor). Cut every pointer to an
     * expired row, otherwise a rotation chain t1 -> t2 -> t3 could only be deleted one row per run.
     */
    @Modifying
    @Query("update RefreshToken t set t.replacedById = null where t.replacedById in (select e.id from RefreshToken e where e.expiresAt < :before)")
    fun detachFromExpired(before: Instant): Int

    /** Cleanup, step 2: delete all expired rows (call in the same transaction, after [detachFromExpired]). */
    @Modifying
    @Query("delete from RefreshToken t where t.expiresAt < :before")
    fun deleteExpired(before: Instant): Int
}
