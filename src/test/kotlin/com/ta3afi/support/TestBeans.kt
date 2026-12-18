package com.ta3afi.support

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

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
}
