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

/** Test-only endpoints that fail with database errors, to prove how the error handler answers each one. */
@RestController
class FaultProbeController {
    @GetMapping("/api/v1/test/fault/lock-timeout")
    fun lockTimeout(): String = throw org.springframework.jdbc.UncategorizedSQLException("task", "SELECT 1", java.sql.SQLException("canceling statement due to lock timeout", "55P03"))

    @GetMapping("/api/v1/test/fault/other-sql")
    fun otherSql(): String = throw org.springframework.jdbc.UncategorizedSQLException("task", "SELECT secret_column FROM secret_table", java.sql.SQLException("secret_table exploded", "XX000"))

    @GetMapping("/api/v1/test/fault/cannot-acquire")
    fun cannotAcquire(): String = throw org.springframework.dao.CannotAcquireLockException("could not obtain lock on secret_table")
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

/** Stands in for Paymob's order API. Signature checking is the real code. */
class FakeGateway : com.ta3afi.payments.PaymentGateway {
    override val name = "PAYMOB"
    /** Runs with the new order id before the service gets it back: a callback can arrive that early. */
    @Volatile var beforeReply: ((String) -> Unit)? = null

    override fun createOrder(command: com.ta3afi.payments.OrderCommand): com.ta3afi.payments.GatewayOrder {
        val order = System.nanoTime().toString()
        beforeReply?.invoke(order)
        return com.ta3afi.payments.GatewayOrder(order, "https://checkout.test/${command.paymentId}")
    }
}

/** Real time unless a test sets [at]. */
class MovableTime : com.ta3afi.common.config.ServerTime {
    @Volatile var at: java.time.Instant? = null
    override fun now(): java.time.Instant = at ?: java.time.Instant.now()
}

@TestConfiguration
class TestBeans {
    @Bean
    @Primary
    fun movableTime() = MovableTime()

    @Bean
    @Primary
    fun fakeGateway() = FakeGateway()

    @Bean
    fun boomProbeController() = BoomProbeController()

    @Bean
    fun faultProbeController() = FaultProbeController()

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
