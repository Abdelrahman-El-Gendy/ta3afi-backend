package com.ta3afi.common.audit

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.sql.Types
import java.util.UUID

/** Appends rows to the append-only `audit_log` and `sensitive_access_log` tables. */
@Component
class AuditLogWriter(private val jdbc: JdbcTemplate) {

    fun write(
        branchId: UUID?,
        actorUserId: UUID?,
        action: String,
        entityType: String,
        entityId: String?,
        detailsJson: String = "{}",
        ip: String? = null,
    ) {
        jdbc.update(
            """
            INSERT INTO audit_log (branch_id, actor_user_id, action, entity_type, entity_id, details, ip_address)
            VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::inet)
            """.trimIndent(),
            { ps ->
                ps.setObject(1, branchId)
                ps.setObject(2, actorUserId)
                ps.setString(3, action)
                ps.setString(4, entityType)
                ps.setObject(5, entityId, Types.VARCHAR)
                ps.setString(6, detailsJson)
                ps.setObject(7, ip, Types.VARCHAR)
            },
        )
    }

    fun writeSensitiveAccess(
        branchId: UUID?,
        actorUserId: UUID,
        patientId: UUID,
        resourceType: String,
        resourceId: String?,
        ip: String? = null,
    ) {
        jdbc.update(
            """
            INSERT INTO sensitive_access_log (branch_id, actor_user_id, patient_id, resource_type, resource_id, ip_address)
            VALUES (?, ?, ?, ?, ?, ?::inet)
            """.trimIndent(),
            { ps ->
                ps.setObject(1, branchId)
                ps.setObject(2, actorUserId)
                ps.setObject(3, patientId)
                ps.setString(4, resourceType)
                ps.setObject(5, resourceId, Types.VARCHAR)
                ps.setObject(6, ip, Types.VARCHAR)
            },
        )
    }
}
