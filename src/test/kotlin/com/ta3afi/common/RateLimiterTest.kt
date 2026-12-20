package com.ta3afi.common

import com.ta3afi.common.error.TooManyRequestsException
import com.ta3afi.common.ratelimit.RateLimiter
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import java.time.Duration

class RateLimiterTest {
    private val keys = slot<List<String>>()
    private val reply = slot<List<Long>>()
    private var next: List<Long> = listOf(1L, 60_000L)
    private val redis = mockk<StringRedisTemplate> {
        every { execute(any<RedisScript<List<Long>>>(), capture(keys), *anyVararg()) } answers { next }
    }
    private val limiter = RateLimiter(redis)

    @Test
    fun `uses one script call and the documented key format`() {
        next = listOf(1L, 60_000L)
        assertTrue(limiter.tryAcquire("login", "1.2.3.4", 5, Duration.ofMinutes(1)).allowed)
        assertEquals(listOf("rl:login:1.2.3.4"), keys.captured)
    }

    @Test
    fun `over the limit is rejected with the remaining ttl rounded up to seconds`() {
        next = listOf(6L, 41_500L)
        val d = limiter.tryAcquire("login", "a@b.c", 5, Duration.ofMinutes(1))
        assertFalse(d.allowed)
        assertEquals(42L, d.retryAfterSeconds)
        assertEquals(42L, assertThrows<TooManyRequestsException> { limiter.check("login", "a@b.c", 5, Duration.ofMinutes(1)) }.retryAfterSeconds)
    }
}
