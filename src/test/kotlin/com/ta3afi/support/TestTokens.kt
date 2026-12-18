package com.ta3afi.support

import com.ta3afi.common.config.AppProperties
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtEncoder
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/** Mints access tokens the same way the auth phase will. */
@Component
class TestTokens(private val encoder: JwtEncoder, private val props: AppProperties) {
    fun token(role: String?, branchId: UUID? = null, userId: UUID = UUID.randomUUID(), ttlSeconds: Long = 300): String {
        val now = Instant.now()
        val claims = JwtClaimsSet.builder()
            .issuer(props.jwt.issuer)
            .subject(userId.toString())
            .issuedAt(now)
            .expiresAt(now.plusSeconds(ttlSeconds))
            .apply {
                role?.let { claim("role", it) }
                branchId?.let { claim("branch_id", it.toString()) }
            }
            .build()
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).tokenValue
    }

    fun bearer(role: String?, branchId: UUID? = null, userId: UUID = UUID.randomUUID()) = "Bearer ${token(role, branchId, userId)}"
}
