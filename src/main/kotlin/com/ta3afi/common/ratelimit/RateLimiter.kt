package com.ta3afi.common.ratelimit

import com.ta3afi.common.error.TooManyRequestsException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * Fixed-window counter in Redis. Keys follow `rl:{endpoint}:{ip}` and `rl:{endpoint}:{account}`.
 * Later phases call [check] once per dimension (IP and account) on login, signup, OTP and invitations.
 */
@Component
class RateLimiter(private val redis: StringRedisTemplate) {

    data class Decision(val allowed: Boolean, val retryAfterSeconds: Long)

    fun tryAcquire(endpoint: String, subject: String, limit: Int, window: Duration): Decision {
        val key = "rl:$endpoint:$subject"
        val count = redis.opsForValue().increment(key) ?: 1L
        if (count == 1L) redis.expire(key, window)
        if (count <= limit) return Decision(true, 0)
        val ttl = redis.getExpire(key).takeIf { it > 0 } ?: window.seconds
        return Decision(false, ttl)
    }

    /** Throws [TooManyRequestsException] (HTTP 429 + Retry-After) when the limit is exceeded. */
    fun check(endpoint: String, subject: String, limit: Int, window: Duration) {
        val decision = tryAcquire(endpoint, subject, limit, window)
        if (!decision.allowed) throw TooManyRequestsException(decision.retryAfterSeconds)
    }
}
