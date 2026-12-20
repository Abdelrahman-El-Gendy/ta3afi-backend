package com.ta3afi.support

import com.ta3afi.common.notification.EmailMessage
import com.ta3afi.common.notification.EmailSender
import com.ta3afi.common.notification.PushMessage
import com.ta3afi.common.notification.PushSender
import com.ta3afi.permissions.PermissionService
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.util.concurrent.CopyOnWriteArrayList

/** Stands in for SMTP: tests read the OTPs, invitation codes and links out of the "sent" emails. */
class CapturedMail : EmailSender {
    val sent = CopyOnWriteArrayList<EmailMessage>()
    override fun send(message: EmailMessage) { sent += message }

    /** The first capture group of [regex] in the newest email to [to], or null. */
    fun extract(to: String, regex: String): String? =
        sent.lastOrNull { it.to.equals(to, ignoreCase = true) && Regex(regex).containsMatchIn(it.body) }
            ?.let { Regex(regex).find(it.body)!!.groupValues[1] }
}

/** Stands in for FCM: tests read the pushes that would have been sent. */
class CapturedPush : PushSender {
    val sent = CopyOnWriteArrayList<PushMessage>()
    override fun send(message: PushMessage) { sent += message }
}

/** Test-only endpoint that exercises the custom PermissionEvaluator. */
@RestController
class PermissionProbeController {
    @GetMapping("/api/v1/test/equipment")
    @PreAuthorize("hasPermission(null, 'EQUIPMENT_MANAGE')")
    fun equipment() = "ok"
}

/** Test-only endpoint that fails with an unexpected exception (the 500 catch-all must not leak details). */
@RestController
class BoomProbeController {
    @GetMapping("/api/v1/test/boom")
    fun boom(): String = throw IllegalStateException("secret internal detail")
}

/** Audited and transactional; it marks its own transaction rollback-only, so a correctly ordered audit row must vanish. */
@org.springframework.stereotype.Service
class AuditedTxProbe {
    @org.springframework.transaction.annotation.Transactional
    @com.ta3afi.common.audit.Audited(action = "TX_PROBE", entityType = "PROBE", entityId = "'tx-rollback'")
    fun runAndRollBack() {
        org.springframework.transaction.interceptor.TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
    }
}

@TestConfiguration
class TestBeans {
    @Bean
    fun boomProbeController() = BoomProbeController()

    @Bean
    fun auditedTxProbe() = AuditedTxProbe()

    @Bean
    @Primary
    fun capturedMail() = CapturedMail()

    @Bean
    @Primary
    fun capturedPush() = CapturedPush()

    @Bean
    fun permissionProbeController() = PermissionProbeController()
}
