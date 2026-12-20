package com.ta3afi.common.audit

import com.ta3afi.common.security.CurrentUser
import org.aspectj.lang.JoinPoint
import org.aspectj.lang.annotation.AfterReturning
import org.aspectj.lang.annotation.Aspect
import org.aspectj.lang.reflect.MethodSignature
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.context.expression.MethodBasedEvaluationContext
import org.springframework.core.DefaultParameterNameDiscoverer
import org.springframework.expression.spel.standard.SpelExpressionParser
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/**
 * Writes an audit_log row after a successful @Audited method. It joins the caller's transaction,
 * so the audit row and the change commit (or roll back) together.
 */
@Aspect
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
class AuditAspect(private val writer: AuditLogWriter) {

    private val parser = SpelExpressionParser()
    private val names = DefaultParameterNameDiscoverer()

    @AfterReturning(
        pointcut = "@annotation(audited)",
        returning = "result",
    )
    fun audit(jp: JoinPoint, audited: Audited, result: Any?) {
        val entityId = audited.entityId.takeIf { it.isNotBlank() }?.let { evaluate(jp, it, result) }
        val ip = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.remoteAddr
        writer.write(
            branchId = CurrentUser.branchId(),
            actorUserId = CurrentUser.id(),
            action = audited.action,
            entityType = audited.entityType,
            entityId = entityId,
            ip = ip,
        )
    }

    private fun evaluate(jp: JoinPoint, expression: String, result: Any?): String? {
        val method = (jp.signature as MethodSignature).method
        val ctx = MethodBasedEvaluationContext(jp.target, method, jp.args, names)
        ctx.setVariable("result", result)
        return parser.parseExpression(expression).getValue(ctx)?.toString()
    }
}
