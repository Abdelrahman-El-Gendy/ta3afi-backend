package com.ta3afi.users

import com.ta3afi.assistants.DoctorAssistantRepository
import com.ta3afi.auth.TokenService
import com.ta3afi.common.audit.AuditDetails
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.ApiException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.security.HashService
import jakarta.persistence.criteria.Predicate
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.domain.Specification
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** Manager management: list, promote, add managers, suspend, reactivate, remove (soft delete). Always inside the manager's branch. */
@Service
class UserAdminService(
    private val users: UserRepository,
    private val current: CurrentUserService,
    private val tokens: TokenService,
    private val assistantLinks: DoctorAssistantRepository,
    private val encoder: PasswordEncoder,
    private val jdbc: JdbcTemplate,
    private val devices: com.ta3afi.devices.DeviceService,
) {
    @Transactional(readOnly = true)
    fun list(role: Role?, status: UserStatus?, pageable: Pageable): Page<User> {
        val branchId = current.user().branchId
        val spec = Specification<User> { root, _, cb ->
            val p = mutableListOf<Predicate>(cb.equal(root.get<UUID>("branchId"), branchId), cb.isNull(root.get<Instant>("deletedAt")))
            role?.let { p += cb.equal(root.get<Role>("role"), it) }
            status?.let { p += cb.equal(root.get<UserStatus>("status"), it) }
            cb.and(*p.toTypedArray())
        }
        return users.findAll(spec, pageable)
    }

    @Transactional
    @Audited(action = "MANAGER_CREATED", entityType = "USER", entityId = "#result.id")
    fun createManager(email: String, password: String, firstName: String, lastName: String, locale: String): User {
        val me = current.user()
        if (users.existsByEmailIgnoreCaseAndDeletedAtIsNull(email.trim())) throw ConflictException("email-taken")
        return users.saveAndFlush(
            User(me.branchId, Role.MANAGER, UserStatus.VERIFIED, email.trim(), encoder.encode(password)!!, firstName.trim(), lastName.trim(), null, locale, Instant.now()),
        )
    }

    /**
     * Promotes a verified DOCTOR or ASSISTANT to MANAGER of the same branch (never a patient). Profile rows are
     * kept so history is never lost (ADR-021). A manager is not a doctor's assistant and holds every permission
     * anyway, so assistant links are closed and individual grants are revoked.
     */
    @Transactional
    @Audited(action = "USER_PROMOTED", entityType = "USER", entityId = "#p0")
    fun promote(userId: UUID): User {
        val user = current.inMyBranch(userId)
        if (!user.isStaff || user.status != UserStatus.VERIFIED) throw ConflictException("invalid-state")
        AuditDetails.put("fromRole", user.role)
        AuditDetails.put("toRole", Role.MANAGER)
        user.role = Role.MANAGER
        AuditDetails.put(
            "assistantLinksClosed",
            jdbc.update("UPDATE doctor_assistants SET unassigned_at = now() WHERE unassigned_at IS NULL AND (doctor_id = ? OR assistant_id = ?)", userId, userId),
        )
        AuditDetails.put("permissionsRevoked", jdbc.update("UPDATE user_permissions SET revoked_at = now() WHERE user_id = ? AND revoked_at IS NULL", userId))
        return user
    }

    @Transactional
    @Audited(action = "USER_SUSPENDED", entityType = "USER", entityId = "#p0")
    fun suspend(userId: UUID): User {
        val user = target(userId)
        if (user.status != UserStatus.VERIFIED) throw ConflictException("invalid-state")
        guardLastManager(user)
        AuditDetails.put("fromStatus", user.status)
        AuditDetails.put("toStatus", UserStatus.SUSPENDED)
        user.status = UserStatus.SUSPENDED
        tokens.revokeAllFor(userId)
        devices.revokeAllFor(userId)
        return user
    }

    @Transactional
    @Audited(action = "USER_REACTIVATED", entityType = "USER", entityId = "#p0")
    fun reactivate(userId: UUID): User {
        val user = target(userId)
        if (user.status != UserStatus.SUSPENDED) throw ConflictException("invalid-state")
        AuditDetails.put("fromStatus", user.status)
        AuditDetails.put("toStatus", UserStatus.VERIFIED)
        user.status = UserStatus.VERIFIED
        return user
    }

    /** Soft delete: the row stays so sessions, payments and audit rows keep pointing at it. */
    @Transactional
    @Audited(action = "USER_REMOVED", entityType = "USER", entityId = "#p0")
    fun remove(userId: UUID) {
        val user = target(userId)
        guardLastManager(user)
        val now = Instant.now()
        user.deletedAt = now
        tokens.revokeAllFor(userId)
        devices.revokeAllFor(userId)
        jdbc.update("UPDATE user_qr_codes SET revoked_at = now() WHERE user_id = ? AND revoked_at IS NULL", userId)
        jdbc.update("UPDATE doctor_assistants SET unassigned_at = now() WHERE unassigned_at IS NULL AND (doctor_id = ? OR assistant_id = ?)", userId, userId)
    }

    private fun target(userId: UUID): User {
        val me = current.user()
        if (me.id == userId) throw ApiException(HttpStatus.CONFLICT, "self-action")
        return current.inMyBranch(userId)
    }

    private fun guardLastManager(user: User) {
        if (user.role == Role.MANAGER &&
            users.countByBranchIdAndRoleAndStatusAndDeletedAtIsNull(user.branchId, Role.MANAGER, UserStatus.VERIFIED) <= 1
        ) throw ConflictException("last-manager")
    }
}
