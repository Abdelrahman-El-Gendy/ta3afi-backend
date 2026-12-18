package com.ta3afi.permissions

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import org.springframework.security.access.PermissionEvaluator
import org.springframework.security.access.expression.method.DefaultMethodSecurityExpressionHandler
import org.springframework.security.access.expression.method.MethodSecurityExpressionHandler
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Component
import java.io.Serializable
import java.util.UUID

/**
 * Backs `@PreAuthorize("hasPermission(null, 'EQUIPMENT_MANAGE')")`. Managers hold every permission (role and status read from the database).
 * Everyone else is checked against `user_permissions` on each call, so a revoke takes effect immediately
 * (the permission is deliberately NOT cached in the access token).
 */
@Component
class Ta3afiPermissionEvaluator(private val permissions: PermissionService) : PermissionEvaluator {

    override fun hasPermission(authentication: Authentication, targetDomainObject: Any?, permission: Any): Boolean =
        check(authentication, permission.toString())

    override fun hasPermission(authentication: Authentication, targetId: Serializable, targetType: String, permission: Any): Boolean =
        check(authentication, permission.toString())

    private fun check(authentication: Authentication?, code: String?): Boolean {
        val jwt = authentication?.principal as? Jwt ?: return false
        if (code == null) return false
        val userId = runCatching { UUID.fromString(jwt.subject) }.getOrNull() ?: return false
        // Role and status come from the database: a suspended or removed manager holds nothing.
        val role = permissions.activeRole(userId) ?: return false
        if (role == "MANAGER") return true
        return permissions.has(userId, code)
    }
}

@Configuration
class MethodSecurityConfig {
    companion object {
        @Bean
        @JvmStatic
        fun methodSecurityExpressionHandler(@Lazy evaluator: Ta3afiPermissionEvaluator): MethodSecurityExpressionHandler =
            DefaultMethodSecurityExpressionHandler().apply { setPermissionEvaluator(evaluator) }
    }
}
