package com.ta3afi.common.config

import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.transaction.annotation.EnableTransactionManagement

/**
 * The transaction advice must wrap the audit advice (a lower order value runs outside), so an audit row is
 * written inside the business transaction and rolls back with it. AuditAspect uses LOWEST_PRECEDENCE.
 */
@Configuration
@EnableTransactionManagement(order = Ordered.LOWEST_PRECEDENCE - 10)
class TransactionOrderConfig
