package com.ta3afi.auth

import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.ApiException
import com.ta3afi.common.security.HashService
import com.ta3afi.common.security.JwtClaims
import com.ta3afi.common.web.ClientIp
import com.ta3afi.users.User
import com.ta3afi.users.UserRepository
import com.ta3afi.users.UserStatus
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtEncoder
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Short-lived JWT access token plus an opaque, rotating, hashed refresh token with reuse detection. */
@Service
class TokenService(
    private val encoder: JwtEncoder,
    private val refreshTokens: RefreshTokenRepository,
    private val users: UserRepository,
    private val hashes: HashService,
    private val props: AppProperties,
    private val jdbc: JdbcTemplate,
) {
    @Transactional
    fun issue(user: User, deviceName: String?): TokenResponse = issueInFamily(user, UUID.randomUUID(), deviceName).first

    /**
     * Rotation: the presented token is revoked and replaced. Presenting an already-used token means it
     * leaked, so the whole family is revoked (the revocation must commit, hence noRollbackFor).
     */
    @Transactional(noRollbackFor = [ApiException::class])
    fun refresh(rawToken: String, deviceName: String?): TokenResponse {
        val now = Instant.now()
        val stored = refreshTokens.findByTokenHash(hashes.hash(rawToken)) ?: throw invalid()
        if (stored.revokedAt != null) {
            refreshTokens.revokeFamily(stored.familyId, now)
            throw invalid()
        }
        if (stored.expiresAt.isBefore(now)) throw invalid()
        val user = users.findByIdAndDeletedAtIsNull(stored.userId)?.takeIf { it.status == UserStatus.VERIFIED } ?: throw invalid()
        val (response, newRow) = issueInFamily(user, stored.familyId, deviceName ?: stored.deviceName)
        stored.revokedAt = now
        stored.replacedById = newRow.id
        return response
    }

    @Transactional
    fun revoke(rawToken: String) {
        refreshTokens.findByTokenHash(hashes.hash(rawToken))?.let { refreshTokens.revokeFamily(it.familyId, Instant.now()) }
    }

    @Transactional
    fun revokeAllFor(userId: UUID) {
        refreshTokens.revokeAllForUser(userId, Instant.now())
    }

    private fun issueInFamily(user: User, family: UUID, deviceName: String?): Pair<TokenResponse, RefreshToken> {
        val now = Instant.now()
        val accessTtl = Duration.ofMinutes(props.jwt.accessTokenTtlMinutes)
        val claims = JwtClaimsSet.builder()
            .issuer(props.jwt.issuer)
            .subject(user.id.toString())
            .issuedAt(now)
            .expiresAt(now.plus(accessTtl))
            .claim(JwtClaims.ROLE, user.role.name)
            .claim(JwtClaims.BRANCH_ID, user.branchId.toString())
            .build()
        val access = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).tokenValue
        val raw = hashes.randomToken(48)
        val refreshTtl = Duration.ofDays(props.auth.refreshTokenTtlDays)
        val row = refreshTokens.saveAndFlush(
            RefreshToken(userId = user.id!!, familyId = family, tokenHash = hashes.hash(raw), expiresAt = now.plus(refreshTtl), deviceName = deviceName),
        )
        ClientIp.currentOrNull()?.let { jdbc.update("UPDATE refresh_tokens SET ip_address = ?::inet WHERE id = ?", it, row.id) }
        return TokenResponse(access, expiresIn = accessTtl.seconds, refreshToken = raw, refreshExpiresIn = refreshTtl.seconds) to row
    }

    private fun invalid() = ApiException(HttpStatus.UNAUTHORIZED, "invalid-refresh-token")
}
