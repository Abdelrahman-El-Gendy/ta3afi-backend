package com.ta3afi.common.persistence

import com.ta3afi.common.security.CurrentUser
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.domain.AuditorAware
import org.springframework.data.jpa.repository.config.EnableJpaAuditing
import java.util.Optional
import java.util.UUID

@Configuration
@EnableJpaAuditing(auditorAwareRef = "auditorAware")
class AuditingConfig {
    @Bean
    fun auditorAware(): AuditorAware<UUID> = AuditorAware { Optional.ofNullable(CurrentUser.id()) }
}
