package com.ta3afi.auth

import com.ta3afi.branch.BranchRepository
import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.ApiException
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.notification.LocalizedMailer
import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.common.ratelimit.RateLimiter
import com.ta3afi.common.security.HashService
import com.ta3afi.common.web.ClientIp
import com.ta3afi.invites.InvitationRepository
import com.ta3afi.users.PatientProfile
import com.ta3afi.users.PatientProfileRepository
import com.ta3afi.users.Role
import com.ta3afi.users.StaffProfile
import com.ta3afi.users.StaffProfileRepository
import com.ta3afi.users.User
import com.ta3afi.users.UserRepository
import com.ta3afi.users.UserStatus
import org.springframework.context.i18n.LocaleContextHolder
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Service
class AuthService(
    private val users: UserRepository,
    private val staffProfiles: StaffProfileRepository,
    private val patientProfiles: PatientProfileRepository,
    private val branches: BranchRepository,
    private val invitations: InvitationRepository,
    private val encoder: PasswordEncoder,
    private val hashes: HashService,
    private val otp: OtpService,
    private val tokens: TokenService,
    private val mailer: LocalizedMailer,
    private val inbox: NotificationInbox,
    private val limiter: RateLimiter,
    private val jdbc: JdbcTemplate,
    private val props: AppProperties,
) {
    // A hash to compare against when the email is unknown, so timing does not reveal which emails exist.
    private val dummyHash by lazy { encoder.encode("not-a-real-password") }

    private fun locale() = if (LocaleContextHolder.getLocale().language == "en") "en" else "ar"

    private fun limit(endpoint: String, email: String, ipLimit: Int, accountLimit: Int, window: Duration) {
        limiter.check(endpoint, "ip:${ClientIp.current()}", ipLimit, window)
        limiter.check(endpoint, "account:${email.trim().lowercase()}", accountLimit, window)
    }

    // ---------------------------------------------------------------- patient

    @Transactional
    fun signupPatient(r: PatientSignupRequest): SignupResponse {
        limit("signup", r.email, 20, 5, Duration.ofHours(1))
        val branchId = if (r.branchId != null) {
            branches.findById(r.branchId).filter { it.deletedAt == null }.orElseThrow { BadRequestException("no-branch") }.id!!
        } else {
            branches.findFirstByDeletedAtIsNullOrderByCreatedAtAsc()?.id ?: throw ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no-branch")
        }
        val hash = encoder.encode(r.password)!! // computed first so both paths cost the same time
        val existing = users.findByEmailIgnoreCaseAndDeletedAtIsNull(r.email.trim())
        if (existing != null) {
            // Same answer as a new signup, so the response never reveals that the email is registered.
            // The real owner is told by email instead.
            mailer.send(existing.email, existing.preferredLocale, "already-registered")
            return SignupResponse(UUID.randomUUID(), UserStatus.PENDING)
        }
        val user = saveNewUser(
            User(branchId, Role.PATIENT, UserStatus.PENDING, r.email.trim(), hash, r.firstName.trim(), r.lastName.trim(), r.phone, locale()),
        )
        patientProfiles.save(PatientProfile(user.id!!, r.dateOfBirth, r.gender, r.emergencyContactName, r.emergencyContactPhone))
        sendOtp(user)
        return SignupResponse(user.id!!, user.status)
    }

    // ------------------------------------------------------------ doctor / assistant

    @Transactional
    fun signupStaff(r: StaffSignupRequest): SignupResponse {
        limit("signup-staff", r.email, 20, 5, Duration.ofHours(1))
        // One generic failure for unknown, used, revoked, expired and mismatched-email invitations.
        val invitation = invitations.findByCodeHash(hashes.hash(r.invitationCode.trim().uppercase()))
            ?.takeIf { it.isOpen() && it.email.equals(r.email.trim(), ignoreCase = true) }
            ?: throw BadRequestException("invitation-invalid")
        if (!r.shiftEnd.isAfter(r.shiftStart)) throw BadRequestException("invalid-shift")
        if (invitation.role == Role.DOCTOR) validateSpecialties(r)

        val user = saveNewUser(
            User(invitation.branchId, invitation.role, UserStatus.PENDING, r.email.trim(), encoder.encode(r.password)!!, r.firstName.trim(), r.lastName.trim(), r.phone, locale()),
        )
        staffProfiles.save(StaffProfile(user.id!!, r.seniority, r.shiftStart, r.shiftEnd, r.joinDate, r.expectedPromotionDate))
        if (invitation.role == Role.DOCTOR) {
            val primary = r.primarySpecialtyId ?: r.specialtyIds.first()
            r.specialtyIds.distinct().forEach {
                jdbc.update("INSERT INTO doctor_specialties (doctor_id, specialty_id, is_primary) VALUES (?, ?, ?)", user.id, it, it == primary)
            }
        }
        invitation.usedAt = Instant.now()
        invitation.usedByUserId = user.id

        // Tell every manager of the branch: inbox entry plus push.
        users.findByBranchIdAndRoleAndStatusAndDeletedAtIsNull(user.branchId, Role.MANAGER, UserStatus.VERIFIED).forEach {
            inbox.notify(it.id!!, user.branchId, "APPROVAL_REQUEST", "approval-request", mapOf("name" to user.fullName, "role" to user.role.name), mapOf("userId" to user.id.toString()))
        }
        return SignupResponse(user.id!!, user.status)
    }

    private fun validateSpecialties(r: StaffSignupRequest) {
        if (r.specialtyIds.isEmpty()) throw BadRequestException("invalid-specialty")
        if (r.primarySpecialtyId != null && r.primarySpecialtyId !in r.specialtyIds) throw BadRequestException("invalid-specialty")
        val ids = r.specialtyIds.distinct()
        val found = jdbc.queryForObject(
            "SELECT count(*) FROM specialties WHERE is_active AND id IN (${ids.joinToString(",") { "?" }})", Long::class.java, *ids.toTypedArray(),
        )
        if (found != ids.size.toLong()) throw BadRequestException("invalid-specialty")
    }

    private fun saveNewUser(user: User): User {
        if (users.existsByEmailIgnoreCaseAndDeletedAtIsNull(user.email)) throw ConflictException("email-taken")
        try {
            return users.saveAndFlush(user)
        } catch (e: DataIntegrityViolationException) { // lost a race against the unique index
            throw ConflictException("email-taken")
        }
    }

    // -------------------------------------------------------------------- OTP

    private fun sendOtp(user: User) {
        mailer.send(user.email, user.preferredLocale, "otp", otp.issue(user.id!!, OtpService.EMAIL_VERIFY), props.auth.otpTtlMinutes)
    }

    /** Patients verify while PENDING; staff only after the manager approved them (APPROVED). */
    private fun awaitingVerification(u: User) =
        (u.role == Role.PATIENT && u.status == UserStatus.PENDING) || (u.isStaff && u.status == UserStatus.APPROVED)

    @Transactional(noRollbackFor = [ApiException::class])
    fun verifyOtp(email: String, code: String) {
        limit("otp-verify", email, 30, 10, Duration.ofMinutes(15))
        val user = users.findByEmailIgnoreCaseAndDeletedAtIsNull(email.trim())?.takeIf { awaitingVerification(it) }
            ?: throw BadRequestException("invalid-otp")
        if (!otp.verify(user.id!!, OtpService.EMAIL_VERIFY, code)) throw BadRequestException("invalid-otp")
        user.status = UserStatus.VERIFIED
        user.emailVerifiedAt = Instant.now()
    }

    /** Always succeeds from the caller's point of view, so it cannot be used to discover accounts. */
    @Transactional
    fun resendOtp(email: String) {
        limit("otp-resend", email, 20, 3, Duration.ofMinutes(15))
        users.findByEmailIgnoreCaseAndDeletedAtIsNull(email.trim())?.takeIf { awaitingVerification(it) }?.let { sendOtp(it) }
    }

    // --------------------------------------------------------- refresh / logout

    fun refresh(rawToken: String, deviceName: String?): TokenResponse {
        limiter.check("refresh", "ip:${ClientIp.current()}", 120, Duration.ofMinutes(15))
        return tokens.refresh(rawToken, deviceName)
    }

    fun logout(rawToken: String) {
        limiter.check("logout", "ip:${ClientIp.current()}", 60, Duration.ofMinutes(15))
        tokens.revoke(rawToken)
    }

    // ----------------------------------------------------------------- login

    /**
     * Failed logins are throttled per (account, client IP), not per account alone: an attacker who knows an email
     * can only block their own address, never the real user (ADR-029). A throttled attempt answers 401
     * `invalid-credentials`, exactly like a wrong password, and is not counted. A high account-wide failure
     * ceiling stops a botnet that spreads guesses over many addresses.
     */
    @Transactional(noRollbackFor = [ApiException::class])
    fun login(r: LoginRequest): TokenResponse {
        val email = r.email.trim().lowercase()
        val ip = ClientIp.current()
        limiter.check("login", "ip:$ip", 30, Duration.ofMinutes(15))
        val window = Duration.ofMinutes(props.auth.lockMinutes)
        val pairKey = "pair:$email|$ip"
        val accountKey = "account:$email"
        val throttled = limiter.isOver("login-fail", pairKey, props.auth.maxFailedLogins) ||
            limiter.isOver("login-fail", accountKey, ACCOUNT_FAILURE_CEILING)
        val user = users.findByEmailIgnoreCaseAndDeletedAtIsNull(email)
        // the password is always hashed, so timing shows neither unknown emails nor throttling
        val passwordOk = encoder.matches(r.password, user?.passwordHash ?: dummyHash)
        if (user == null || throttled || !passwordOk) {
            if (!throttled) {
                limiter.hit("login-fail", pairKey, window)
                limiter.hit("login-fail", accountKey, window)
            }
            throw ApiException(HttpStatus.UNAUTHORIZED, "invalid-credentials")
        }
        if (user.status != UserStatus.VERIFIED) throw ApiException(HttpStatus.FORBIDDEN, "account-not-active", arrayOf(user.status.name))
        limiter.reset("login-fail", pairKey)
        user.lastLoginAt = Instant.now()
        return tokens.issue(user, r.deviceName)
    }

    private companion object {
        const val ACCOUNT_FAILURE_CEILING = 200
    }
}
