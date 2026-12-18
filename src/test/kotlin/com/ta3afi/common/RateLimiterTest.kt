package com.ta3afi.common

import com.ta3afi.common.error.TooManyRequestsException
import com.ta3afi.common.ratelimit.RateLimiter
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import java.time.Duration

class RateLimiterTest {
    private val ops = mockk<ValueOperations<String, String>>()
    private val redis = mockk<StringRedisTemplate> {
        every { opsForValue() } returns ops
        every { expire(any(), any<Duration>()) } returns true
    }
    private val limiter = RateLimiter(redis)

    @Test
    fun `first hit sets the window expiry`() {
        every { ops.increment("rl:login:1.2.3.4") } returns 1L
        assertTrue(limiter.tryAcquire("login", "1.2.3.4", 5, Duration.ofMinutes(1)).allowed)
        verify { redis.expire("rl:login:1.2.3.4", Duration.ofMinutes(1)) }
    }

    @Test
    fun `over the limit is rejected with the remaining ttl`() {
        every { ops.increment(any()) } returns 6L
        every { redis.getExpire(any<String>()) } returns 42L
        val d = limiter.tryAcquire("login", "a@b.c", 5, Duration.ofMinutes(1))
        assertFalse(d.allowed)
        assertEquals(42L, d.retryAfterSeconds)
        assertEquals(42L, assertThrows<TooManyRequestsException> { limiter.check("login", "a@b.c", 5, Duration.ofMinutes(1)) }.retryAfterSeconds)
    }
}
