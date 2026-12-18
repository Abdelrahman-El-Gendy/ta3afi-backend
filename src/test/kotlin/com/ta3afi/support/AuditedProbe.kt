package com.ta3afi.support

import com.ta3afi.common.audit.Audited
import org.springframework.stereotype.Service

/** Test-only service to exercise the audit aspect. */
@Service
class AuditedProbe {
    @Audited(action = "PROBE_RAN", entityType = "PROBE", entityId = "#result")
    fun run(): String = "probe-42"
}
