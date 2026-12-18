package com.ta3afi.auth

import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.security.HashService
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.UUID

/**
 * One-time codes in Redis only: `otp:{userId}:{purpose}` (hashed, TTL) and `otp-attempts:{userId}:{purpose}`.
 * Alphanumeric, 8 characters, 10 minutes, 5 attempts, never stored in plain text.
 */
@Service
class OtpService(
    private val redis: StringRedisTemplate,
    private val hashes: HashService,
    props: AppProperties,
) {
    private val ttl = Duration.ofMinutes(props.auth.otpTtlMinutes)
    private val maxAttempts = props.auth.otpMaxAttempts

    /** Creates a fresh code (replacing any previous one and resetting attempts) and returns it for emailing. */
    fun issue(userId: UUID, purpose: String): String {
        val code = hashes.randomCode(8)
        redis.opsForValue().set(codeKey(userId, purpose), hashes.hash(code), ttl)
        redis.delete(attemptsKey(userId, purpose))
        return code
    }

    /** True when the code matches. Wrong guesses count; after the limit the code is destroyed. */
    fun verify(userId: UUID, purpose: String, submitted: String): Boolean {
        val stored = redis.opsForValue().get(codeKey(userId, purpose)) ?: return false
        val attempts = redis.opsForValue().increment(attemptsKey(userId, purpose)) ?: 1L
        if (attempts == 1L) redis.expire(attemptsKey(userId, purpose), ttl)
        if (attempts > maxAttempts) {
            redis.delete(codeKey(userId, purpose))
            return false // same answer as a wrong code: never reveal that this account has a code
        }
        if (!hashes.matches(submitted.trim().uppercase(), stored)) return false
        redis.delete(listOf(codeKey(userId, purpose), attemptsKey(userId, purpose)))
        return true
    }

    private fun codeKey(userId: UUID, purpose: String) = "otp:$userId:$purpose"
    private fun attemptsKey(userId: UUID, purpose: String) = "otp-attempts:$userId:$purpose"

    companion object {
        const val EMAIL_VERIFY = "EMAIL_VERIFY"
    }
}
