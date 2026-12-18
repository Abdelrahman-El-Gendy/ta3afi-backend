package com.ta3afi.common.audit

import com.ta3afi.common.security.CurrentUser
import com.ta3afi.common.web.ClientIp
import org.aspectj.lang.JoinPoint
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect
import org.aspectj.lang.reflect.MethodSignature
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.context.expression.MethodBasedEvaluationContext
import org.springframework.core.DefaultParameterNameDiscoverer
import org.springframework.expression.spel.standard.SpelExpressionParser
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/**
 * Writes an audit_log row after a successful @Audited method. It joins the caller's transaction,
 * so the audit row and the change commit (or roll back) together.
 */
@Aspect
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
class AuditAspect(private val writer: AuditLogWriter, private val json: JsonMapper) {

    private val parser = SpelExpressionParser()
    private val names = DefaultParameterNameDiscoverer()

    @Around("@annotation(audited)")
    fun audit(pjp: ProceedingJoinPoint, audited: Audited): Any? {
        val outer = AuditDetails.open()
        try {
            val result = pjp.proceed() // an exception skips the audit row, exactly as before
            val entityId = audited.entityId.takeIf { it.isNotBlank() }?.let { evaluate(pjp, it, result) }
            writer.write(
                branchId = CurrentUser.branchId(),
                actorUserId = CurrentUser.id(),
                action = audited.action,
                entityType = audited.entityType,
                entityId = entityId,
                detailsJson = json.writeValueAsString(AuditDetails.snapshot()),
                ip = ClientIp.currentOrNull(),
            )
            return result
        } finally {
            AuditDetails.close(outer)
        }
    }

    private fun evaluate(jp: JoinPoint, expression: String, result: Any?): String? {
        val method = (jp.signature as MethodSignature).method
        val ctx = MethodBasedEvaluationContext(jp.target, method, jp.args, names)
        ctx.setVariable("result", result)
        return parser.parseExpression(expression).getValue(ctx)?.toString()
    }
}
