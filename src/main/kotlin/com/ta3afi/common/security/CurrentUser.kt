package com.ta3afi.common.security

import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import java.util.UUID

/** Reads the authenticated user from the JWT in the security context. */
object CurrentUser {
    private fun jwt(): Jwt? = SecurityContextHolder.getContext().authentication?.principal as? Jwt

    /** JWT `sub` is the user id. Null when unauthenticated or not a UUID. */
    fun id(): UUID? = jwt()?.subject?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    fun branchId(): UUID? = jwt()?.getClaimAsString(JwtClaims.BRANCH_ID)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
}

/** Claim names used in access tokens. Phase 2 issues tokens with these claims. */
object JwtClaims {
    const val ROLE = "role"
    const val BRANCH_ID = "branch_id"
    const val PERMISSIONS = "permissions"
}
