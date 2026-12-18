package com.ta3afi.permissions

import com.ta3afi.common.audit.AuditDetails
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class PermissionInfo(val code: String, val description: String)

/** Grantable permissions (`permissions` + `user_permissions`). Managers implicitly hold all of them. */
@Service
class PermissionService(private val jdbc: JdbcTemplate, private val current: CurrentUserService) {

    fun catalog(): List<PermissionInfo> =
        jdbc.query("SELECT code, description FROM permissions ORDER BY code") { rs, _ -> PermissionInfo(rs.getString(1), rs.getString(2)) }

    fun granted(userId: UUID): List<String> = jdbc.query(
        "SELECT p.code FROM user_permissions up JOIN permissions p ON p.id = up.permission_id WHERE up.user_id = ? AND up.revoked_at IS NULL ORDER BY p.code",
        { rs, _ -> rs.getString(1) }, userId,
    )

    /** The caller's current role if the account is still VERIFIED and not removed, else null (read from the database, not the token). */
    fun activeRole(userId: UUID): String? = jdbc.query(
        "SELECT role FROM users WHERE id = ? AND status = 'VERIFIED' AND deleted_at IS NULL",
        { rs, _ -> rs.getString(1) }, userId,
    ).firstOrNull()

    /** Permissions of another user; only users of the manager's own branch are visible. */
    fun grantedTo(userId: UUID): List<String> {
        current.inMyBranch(userId)
        return granted(userId)
    }

    fun has(userId: UUID, code: String): Boolean = jdbc.queryForObject(
        "SELECT EXISTS (SELECT 1 FROM user_permissions up JOIN permissions p ON p.id = up.permission_id WHERE up.user_id = ? AND p.code = ? AND up.revoked_at IS NULL)",
        Boolean::class.java, userId, code,
    ) == true

    @Transactional
    @Audited(action = "PERMISSION_GRANTED", entityType = "USER", entityId = "#p0")
    fun grant(userId: UUID, code: String) {
        val manager = current.user()
        val target = current.inMyBranch(userId)
        if (target.role != Role.DOCTOR && target.role != Role.ASSISTANT) throw BadRequestException("permission-target")
        val permissionId = permissionId(code)
        AuditDetails.put("permission", code)
        AuditDetails.put("targetRole", target.role)
        jdbc.update(
            """
            INSERT INTO user_permissions (user_id, permission_id, granted_by) VALUES (?, ?, ?)
            ON CONFLICT (user_id, permission_id) DO UPDATE SET revoked_at = NULL, granted_by = EXCLUDED.granted_by, granted_at = now()
            """.trimIndent(),
            userId, permissionId, manager.id,
        )
    }

    @Transactional
    @Audited(action = "PERMISSION_REVOKED", entityType = "USER", entityId = "#p0")
    fun revoke(userId: UUID, code: String) {
        AuditDetails.put("permission", code)
        AuditDetails.put("targetRole", current.inMyBranch(userId).role)
        val changed = jdbc.update(
            "UPDATE user_permissions SET revoked_at = now() WHERE user_id = ? AND permission_id = ? AND revoked_at IS NULL",
            userId, permissionId(code),
        )
        if (changed == 0) throw NotFoundException("permission grant")
    }

    private fun permissionId(code: String): Short =
        jdbc.query("SELECT id FROM permissions WHERE code = ?", { rs, _ -> rs.getShort(1) }, code).firstOrNull()
            ?: throw NotFoundException("permission")
}
