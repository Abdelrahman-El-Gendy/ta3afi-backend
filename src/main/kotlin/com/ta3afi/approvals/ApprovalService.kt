package com.ta3afi.approvals

import com.ta3afi.assistants.AssistantLinkService
import com.ta3afi.auth.OtpService
import com.ta3afi.common.audit.AuditDetails
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.ApiException
import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.notification.LocalizedMailer
import com.ta3afi.invites.InvitationRepository
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.User
import com.ta3afi.users.UserRepository
import com.ta3afi.users.UserStatus
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.domain.Specification
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.util.UriComponentsBuilder
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "user_approvals")
class UserApproval(
    @Column(name = "user_id", nullable = false) var userId: UUID,
    @Column(name = "decided_by", nullable = false) var decidedBy: UUID,
    @Column(nullable = false) var decision: String,
    var reason: String? = null,
    @Column(name = "decided_at", nullable = false) var decidedAt: Instant = Instant.now(),
) {
    @Id @GeneratedValue(strategy = GenerationType.UUID) var id: UUID? = null
}

interface UserApprovalRepository : JpaRepository<UserApproval, UUID>

@Service
class ApprovalService(
    private val users: UserRepository,
    private val approvals: UserApprovalRepository,
    private val invitations: InvitationRepository,
    private val links: AssistantLinkService,
    private val otp: OtpService,
    private val mailer: LocalizedMailer,
    private val current: CurrentUserService,
    private val props: AppProperties,
) {
    /** Staff requests of the manager's branch, by status (PENDING by default). */
    @Transactional(readOnly = true)
    fun list(status: UserStatus, pageable: Pageable): Page<User> {
        val branchId = current.user().branchId
        val spec = Specification<User> { root, _, cb ->
            cb.and(
                cb.equal(root.get<UUID>("branchId"), branchId),
                cb.isNull(root.get<Instant>("deletedAt")),
                cb.equal(root.get<UserStatus>("status"), status),
                root.get<Role>("role").`in`(Role.DOCTOR, Role.ASSISTANT),
            )
        }
        return users.findAll(spec, pageable)
    }

    /** [assistantLink]: null when no link was asked for, LINKED, or the reason it was skipped (the approval itself still went through). */
    data class Approved(val user: User, val assistantLink: String?)

    @Transactional
    @Audited(action = "USER_APPROVED", entityType = "USER", entityId = "#p0")
    fun approve(userId: UUID): Approved {
        val manager = current.user()
        val user = pendingStaff(userId)
        AuditDetails.put("fromStatus", user.status)
        AuditDetails.put("toStatus", UserStatus.APPROVED)
        AuditDetails.put("role", user.role)
        user.status = UserStatus.APPROVED
        // An assistant invited for a specific doctor is linked on approval (rule 2 is checked inside). If the doctor
        // meanwhile got another assistant, was suspended or removed, the assistant is approved anyway and the manager
        // is told, so a stale invitation can never block an approval.
        var assistantLink: String? = null
        if (user.role == Role.ASSISTANT) {
            invitations.findByUsedByUserId(userId)?.assignedDoctorId?.let { doctorId ->
                assistantLink = try {
                    links.link(current.inMyBranch(doctorId), user, assignedBy = manager.id!!, chosenByDoctor = false)
                    "LINKED"
                } catch (e: ApiException) {
                    e.code.takeIf { e.status != HttpStatus.NOT_FOUND } ?: "doctor-unavailable"
                }
                AuditDetails.put("assistantLink", assistantLink)
            }
        }
        approvals.save(UserApproval(userId, manager.id!!, "APPROVED"))
        val link = UriComponentsBuilder.fromUriString(props.auth.verifyLinkBase)
            .queryParam("email", user.email)
            .queryParam("otp", otp.issue(userId, OtpService.EMAIL_VERIFY))
            .build().encode().toUriString()
        mailer.send(user.email, user.preferredLocale, "approved", link, props.auth.otpTtlMinutes)
        return Approved(user, assistantLink)
    }

    @Transactional
    @Audited(action = "USER_DECLINED", entityType = "USER", entityId = "#p0")
    fun decline(userId: UUID, reason: String): User {
        val manager = current.user()
        val user = pendingStaff(userId)
        AuditDetails.put("fromStatus", user.status)
        AuditDetails.put("toStatus", UserStatus.DECLINED)
        AuditDetails.put("role", user.role)
        user.status = UserStatus.DECLINED
        approvals.save(UserApproval(userId, manager.id!!, "DECLINED", reason.trim()))
        mailer.send(user.email, user.preferredLocale, "declined", reason.trim())
        return user
    }

    private fun pendingStaff(userId: UUID): User {
        val user = current.inMyBranch(userId)
        if (!user.isStaff || user.status != UserStatus.PENDING) throw ConflictException("invalid-state")
        return user
    }
}
