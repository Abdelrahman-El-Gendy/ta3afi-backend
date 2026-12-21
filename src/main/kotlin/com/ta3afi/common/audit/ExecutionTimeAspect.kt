package com.ta3afi.common.audit

import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/** Logs the duration of every service method; slow calls are logged as warnings. */
@Aspect
@Component
class ExecutionTimeAspect {
    private val log = LoggerFactory.getLogger("execution-time")

    @Around("within(@org.springframework.stereotype.Service *)")
    fun measure(pjp: ProceedingJoinPoint): Any? {
        val start = System.nanoTime()
        try {
            return pjp.proceed()
        } finally {
            val ms = (System.nanoTime() - start) / 1_000_000
            val name = "${pjp.signature.declaringType.simpleName}.${pjp.signature.name}"
            if (ms >= SLOW_MS) log.warn("{} took {} ms (slow)", name, ms) else log.debug("{} took {} ms", name, ms)
        }
    }

    private companion object {
        const val SLOW_MS = 500L
    }
}
