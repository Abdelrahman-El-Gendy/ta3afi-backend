package com.ta3afi.common.audit

import com.ta3afi.common.security.CurrentUser
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.util.UUID

/**
 * Records a read of a patient's medical data (core rule 4). Later phases call [record]
 * from the services that serve health profiles, session notes and treatment plans.
 */
@Component
class SensitiveAccess(private val writer: AuditLogWriter) {
    fun record(patientId: UUID, resourceType: String, resourceId: String? = null) {
        val actor = CurrentUser.id() ?: return
        val ip = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.remoteAddr
        writer.writeSensitiveAccess(CurrentUser.branchId(), actor, patientId, resourceType, resourceId, ip)
    }
}
