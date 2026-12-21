package com.ta3afi.common.audit

import com.ta3afi.common.security.CurrentUser
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect
import org.aspectj.lang.reflect.MethodSignature
import org.springframework.context.expression.MethodBasedEvaluationContext
import org.springframework.core.DefaultParameterNameDiscoverer
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.expression.spel.standard.SpelExpressionParser
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Marks a service method that returns a patient's medical data. After it returns successfully, [SensitiveReadAspect]
 * writes one `sensitive_access_log` row per patient (core rule 4). A patient reading their own data is not logged:
 * the log exists to answer "which staff member looked at this patient".
 *
 * @param resource e.g. HEALTH_PROFILE, TREATMENT_SESSION, TREATMENT_PLAN
 * @param patient SpEL (with `#result` and the parameters) giving the patient id, or an Iterable of patient ids
 * @param resourceId optional SpEL for the id of the record that was read
 *
 * The annotated method must not be `@Transactional(readOnly = true)`: the log row is written in its transaction.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class SensitiveRead(val resource: String, val patient: String, val resourceId: String = "")

@Aspect
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
class SensitiveReadAspect(private val access: SensitiveAccess) {
    private val parser = SpelExpressionParser()
    private val names = DefaultParameterNameDiscoverer()

    @Around("@annotation(read)")
    fun log(pjp: ProceedingJoinPoint, read: SensitiveRead): Any? {
        val result = pjp.proceed()
        val method = (pjp.signature as MethodSignature).method
        val ctx = MethodBasedEvaluationContext(pjp.target, method, pjp.args, names).apply { setVariable("result", result) }
        val resourceId = read.resourceId.takeIf { it.isNotBlank() }?.let { parser.parseExpression(it).getValue(ctx)?.toString() }
        val actor = CurrentUser.id()
        val patients = when (val v = parser.parseExpression(read.patient).getValue(ctx)) {
            null -> emptyList()
            is Iterable<*> -> v.filterNotNull().map { it.toString() }
            else -> listOf(v.toString())
        }.map(UUID::fromString).distinct()
        patients.filter { it != actor }.forEach { access.record(it, read.resource, resourceId) }
        return result
    }
}
