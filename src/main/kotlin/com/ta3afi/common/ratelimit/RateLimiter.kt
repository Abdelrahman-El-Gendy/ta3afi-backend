package com.ta3afi.common.ratelimit

import com.ta3afi.common.error.TooManyRequestsException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * Fixed-window counter in Redis. Keys follow `rl:{endpoint}:{ip}` and `rl:{endpoint}:{account}`.
 * Later phases call [check] once per dimension (IP and account) on login, signup, OTP and invitations.
 *
 * Increment and expiry run in ONE Lua script, so a crash between the two can never leave a counter
 * without a TTL (which would block that IP or account forever). A key that somehow has no TTL is repaired.
 */
@Component
class RateLimiter(private val redis: StringRedisTemplate) {

    data class Decision(val allowed: Boolean, val retryAfterSeconds: Long)

    fun tryAcquire(endpoint: String, subject: String, limit: Int, window: Duration): Decision {
        val key = "rl:$endpoint:$subject"
        val result = redis.execute(SCRIPT, listOf(key), window.toMillis().toString())
        val count = result[0]
        if (count <= limit) return Decision(true, 0)
        val ttlSeconds = (result[1] + 999) / 1000
        return Decision(false, ttlSeconds.coerceAtLeast(1))
    }

    /** True when the counter has already reached [limit] (reads only, never counts). */
    fun isOver(endpoint: String, subject: String, limit: Int): Boolean =
        (redis.opsForValue().get("rl:$endpoint:$subject")?.toLongOrNull() ?: 0L) >= limit

    /** Counts one event without ever rejecting it (for failures that are throttled elsewhere). */
    fun hit(endpoint: String, subject: String, window: Duration) {
        tryAcquire(endpoint, subject, Int.MAX_VALUE, window)
    }

    fun reset(endpoint: String, subject: String) {
        redis.delete("rl:$endpoint:$subject")
    }

    /** Throws [TooManyRequestsException] (HTTP 429 + Retry-After) when the limit is exceeded. */
    fun check(endpoint: String, subject: String, limit: Int, window: Duration) {
        val decision = tryAcquire(endpoint, subject, limit, window)
        if (!decision.allowed) throw TooManyRequestsException(decision.retryAfterSeconds)
    }

    private companion object {
        /** Returns {count, remaining ttl in ms}. PTTL < 0 means the key has no expiry yet, so set it. */
        @Suppress("UNCHECKED_CAST")
        val SCRIPT = DefaultRedisScript<List<Long>>(
            """
            local c = redis.call('INCR', KEYS[1])
            if redis.call('PTTL', KEYS[1]) < 0 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
            return {c, redis.call('PTTL', KEYS[1])}
            """.trimIndent(),
        ).also { it.setResultType(List::class.java as Class<List<Long>>) }
    }
}
