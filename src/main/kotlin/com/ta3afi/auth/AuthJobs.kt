package com.ta3afi.auth

import com.ta3afi.invites.InvitationService
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant

/**
 * Scheduled jobs of this phase (all under ShedLock). OTPs need no job: they live in Redis with a TTL.
 */
@Component
class AuthJobs(private val invitations: InvitationService, private val refreshTokens: RefreshTokenRepository) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "0 5 * * * *")
    @SchedulerLock(name = "expireInvitations", lockAtMostFor = "PT5M", lockAtLeastFor = "PT30S")
    fun expireInvitations() {
        val n = invitations.expireLapsed()
        if (n > 0) log.info("Expired {} invitations", n)
    }

    @Scheduled(cron = "0 30 3 * * *")
    @SchedulerLock(name = "cleanupRefreshTokens", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    @Transactional
    fun cleanupRefreshTokens() {
        val before = Instant.now().minus(Duration.ofDays(7))
        refreshTokens.detachFromExpired(before)
        val n = refreshTokens.deleteExpired(before)
        if (n > 0) log.info("Deleted {} expired refresh tokens", n)
    }
}
