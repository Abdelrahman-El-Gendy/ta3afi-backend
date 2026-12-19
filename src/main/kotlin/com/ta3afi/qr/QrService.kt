package com.ta3afi.qr

import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.ratelimit.RateLimiter
import com.ta3afi.common.security.HashService
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.UserRepository
import com.ta3afi.users.UserStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class QrToken(val token: String, val expiresAt: Instant)

data class QrIdentity(val userId: UUID, val role: Role, val firstName: String, val lastName: String)

/**
 * QR identifiers: a long random token with no personal data inside, stored hashed, short-lived, renewable.
 * Renewing revokes the previous token. Only the backend can turn a token into an identity.
 */
@Service
class QrService(
    private val jdbc: JdbcTemplate,
    private val hashes: HashService,
    private val current: CurrentUserService,
    private val users: UserRepository,
    private val limiter: RateLimiter,
    private val props: AppProperties,
) {
    @Transactional
    fun issue(): QrToken {
        val userId = current.user().id!! // a suspended or removed user gets no QR
        val token = hashes.randomToken(32)
        val expires = Instant.now().plus(Duration.ofMinutes(props.auth.qrTtlMinutes))
        jdbc.update("UPDATE user_qr_codes SET revoked_at = now() WHERE user_id = ? AND revoked_at IS NULL", userId)
        jdbc.update("INSERT INTO user_qr_codes (user_id, token_hash, expires_at) VALUES (?, ?, ?)", userId, hashes.hash(token), java.sql.Timestamp.from(expires))
        return QrToken(token, expires)
    }

    /** The caller's scan permission is enforced by the controller; here the token and the branch are checked. */
    @Transactional(readOnly = true)
    fun resolve(token: String): QrIdentity {
        val scanner = current.user()
        limiter.check("qr-resolve", "account:${scanner.id}", 120, Duration.ofMinutes(1))
        val userId = jdbc.query(
            "SELECT user_id FROM user_qr_codes WHERE token_hash = ? AND revoked_at IS NULL AND expires_at > now()",
            { rs, _ -> rs.getObject(1, UUID::class.java) }, hashes.hash(token),
        ).firstOrNull() ?: throw NotFoundException("qr")
        val user = users.findByIdAndDeletedAtIsNull(userId)
            ?.takeIf { it.branchId == scanner.branchId && it.status == UserStatus.VERIFIED }
            ?: throw NotFoundException("qr")
        return QrIdentity(user.id!!, user.role, user.firstName, user.lastName)
    }
}
