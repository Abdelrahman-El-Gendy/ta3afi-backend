package com.ta3afi.invites

import com.ta3afi.assistants.AssistantLinkService
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.notification.LocalizedMailer
import com.ta3afi.common.ratelimit.RateLimiter
import com.ta3afi.common.security.HashService
import com.ta3afi.common.web.ClientIp
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.UserRepository
import com.ta3afi.users.UserStatus
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Service
class InvitationService(
    private val invitations: InvitationRepository,
    private val users: UserRepository,
    private val assistants: AssistantLinkService,
    private val current: CurrentUserService,
    private val hashes: HashService,
    private val mailer: LocalizedMailer,
    private val limiter: RateLimiter,
    private val props: AppProperties,
) {
    @Transactional
    @Audited(action = "INVITATION_CREATED", entityType = "INVITATION", entityId = "#result.invitation.id")
    fun create(request: CreateInvitationRequest): InvitationCreatedResponse {
        val manager = current.user()
        limiter.check("invite", "ip:${ClientIp.current()}", 60, Duration.ofHours(1))
        limiter.check("invite", "account:${manager.id}", 30, Duration.ofHours(1))
        if (request.role != Role.DOCTOR && request.role != Role.ASSISTANT) throw BadRequestException("invitation-role")
        val email = request.email.trim()
        if (users.existsByEmailIgnoreCaseAndDeletedAtIsNull(email)) throw ConflictException("email-taken")
        invitations.markExpired(Instant.now()) // free the email if an old invitation lapsed
        if (invitations.existsByEmailIgnoreCaseAndUsedAtIsNullAndRevokedAtIsNullAndExpiredAtIsNull(email)) throw ConflictException("invitation-open")

        if (request.role == Role.ASSISTANT && request.assignedDoctorId != null) {
            val doctor = current.inMyBranch(request.assignedDoctorId)
            if (doctor.role != Role.DOCTOR || doctor.status != UserStatus.VERIFIED) throw BadRequestException("invalid-link-target")
            if (!assistants.doctorIsFree(doctor.id!!)) throw ConflictException("doctor-has-assistant")
        }
        if (request.role == Role.DOCTOR && request.assignedDoctorId != null) throw BadRequestException("invitation-role")

        val code = hashes.randomCode(12)
        val invitation = try {
            invitations.saveAndFlush(
                Invitation(
                    branchId = manager.branchId,
                    email = email,
                    role = request.role,
                    assignedDoctorId = request.assignedDoctorId,
                    codeHash = hashes.hash(code),
                    expiresAt = Instant.now().plus(Duration.ofDays(props.auth.invitationTtlDays)),
                ),
            )
        } catch (e: DataIntegrityViolationException) {
            throw ConflictException("invitation-open")
        }
        mailer.send(email, manager.preferredLocale, "invitation", code, props.auth.invitationTtlDays)
        return InvitationCreatedResponse(invitation.toResponse(), code)
    }

    @Transactional(readOnly = true)
    fun list(pageable: Pageable): Page<Invitation> = invitations.findByBranchId(current.user().branchId, pageable)

    @Transactional
    @Audited(action = "INVITATION_REVOKED", entityType = "INVITATION", entityId = "#p0")
    fun revoke(id: UUID): Invitation {
        val manager = current.user()
        val invitation = invitations.findByIdAndBranchId(id, manager.branchId) ?: throw NotFoundException("invitation")
        if (invitation.usedAt != null) throw ConflictException("invitation-used")
        if (invitation.revokedAt == null) {
            invitation.revokedAt = Instant.now()
            invitation.revokedBy = manager.id
        }
        return invitation
    }

    /** Scheduled job: mark lapsed invitations so their emails can be invited again. */
    @Transactional
    fun expireLapsed(): Int = invitations.markExpired(Instant.now())
}
