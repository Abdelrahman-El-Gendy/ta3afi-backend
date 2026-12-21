package com.ta3afi.auth

import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestApi
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MvcResult
import java.util.UUID

/**
 * Every public auth endpoint and invitation creation, per IP and per account: the first `limit` calls
 * are not throttled and call number `limit + 1` is answered 429.
 */
class RateLimitTest : IntegrationTestBase() {
    @Autowired lateinit var api: TestApi

    @BeforeEach fun branch() { api.newBranch() }

    companion object { private val IP_SEQ = java.util.concurrent.atomic.AtomicInteger() }

    private fun email() = "rl-${UUID.randomUUID()}@example.com"
    /** Unique per call across the whole JVM (JUnit makes a new test instance per test), outside TestApi's 10.x range. */
    private fun freshIp(): String { val n = IP_SEQ.incrementAndGet(); return "100.64.${(n / 250) % 250}.${n % 250 + 1}" }

    /** Calls 1..limit must pass, call limit+1 must be throttled. */
    private fun assertLimit(limit: Int, what: String, call: (Int) -> MvcResult) {
        repeat(limit) { assertNotEquals(429, call(it).response.status, "$what: call ${it + 1} of $limit must not be throttled") }
        val over = call(limit)
        assertEquals(429, over.response.status, "$what: call ${limit + 1} must be throttled")
        assertEquals(true, over.response.getHeader("Retry-After") != null, "$what: Retry-After header")
    }

    private fun patient(email: String) = mapOf("email" to email, "password" to TestApi.PASSWORD, "firstName" to "A", "lastName" to "B")
    private fun staff(email: String) = mapOf(
        "invitationCode" to "NOSUCHCODE12", "email" to email, "password" to TestApi.PASSWORD, "firstName" to "A", "lastName" to "B",
        "seniority" to "SENIOR", "shiftStart" to "09:00:00", "shiftEnd" to "17:00:00", "joinDate" to "2026-01-10",
    )

    @Test fun `patient signup per IP`() { val ip = freshIp(); assertLimit(20, "signup ip") { api.post("/api/v1/auth/signup/patient", patient(email()), ipAddress = ip) } }
    @Test fun `patient signup per account`() { val e = email(); assertLimit(5, "signup account") { api.post("/api/v1/auth/signup/patient", patient(e), ipAddress = freshIp()) } }

    @Test fun `staff signup per IP`() { val ip = freshIp(); assertLimit(20, "staff ip") { api.post("/api/v1/auth/signup/staff", staff(email()), ipAddress = ip) } }
    @Test fun `staff signup per account`() { val e = email(); assertLimit(5, "staff account") { api.post("/api/v1/auth/signup/staff", staff(e), ipAddress = freshIp()) } }

    @Test fun `verify otp per IP`() { val ip = freshIp(); assertLimit(30, "verify ip") { api.post("/api/v1/auth/verify-otp", mapOf("email" to email(), "otp" to "ABCDEFGH"), ipAddress = ip) } }
    @Test fun `verify otp per account`() { val e = email(); assertLimit(10, "verify account") { api.post("/api/v1/auth/verify-otp", mapOf("email" to e, "otp" to "ABCDEFGH"), ipAddress = freshIp()) } }

    @Test fun `resend otp per IP`() { val ip = freshIp(); assertLimit(20, "resend ip") { api.post("/api/v1/auth/resend-otp", mapOf("email" to email()), ipAddress = ip) } }
    @Test fun `resend otp per account`() { val e = email(); assertLimit(3, "resend account") { api.post("/api/v1/auth/resend-otp", mapOf("email" to e), ipAddress = freshIp()) } }

    @Test fun `login per IP counts every attempt`() { val ip = freshIp(); assertLimit(30, "login ip") { api.post("/api/v1/auth/login", mapOf("email" to email(), "password" to "wrong-password"), ipAddress = ip) } }

    @Test fun `refresh and logout per IP`() {
        val ip = freshIp()
        assertLimit(120, "refresh ip") { api.post("/api/v1/auth/refresh", mapOf("refreshToken" to "bogus-$it"), ipAddress = ip) }
        val ip2 = freshIp()
        assertLimit(60, "logout ip") { api.post("/api/v1/auth/logout", mapOf("refreshToken" to "bogus-$it"), ipAddress = ip2) }
    }

    @Test fun `unknown email on resend still answers 202`() {
        assertEquals(202, api.post("/api/v1/auth/resend-otp", mapOf("email" to email())).response.status)
    }

    @Test fun `invitation creation per account and per IP`() {
        val branch = api.newBranch()
        val m1 = api.login(api.user(branch, Role.MANAGER).email)
        assertLimit(30, "invite account") { api.post("/api/v1/invitations", mapOf("email" to email(), "role" to "DOCTOR"), m1, ipAddress = freshIp()) }

        val ip = freshIp()
        val m2 = api.login(api.user(branch, Role.MANAGER).email)
        val m3 = api.login(api.user(branch, Role.MANAGER).email)
        // 60 per IP: two managers use 30 each from one address, the next call from a third manager is throttled
        repeat(30) { assertNotEquals(429, api.post("/api/v1/invitations", mapOf("email" to email(), "role" to "DOCTOR"), m2, ipAddress = ip).response.status) }
        repeat(30) { assertNotEquals(429, api.post("/api/v1/invitations", mapOf("email" to email(), "role" to "DOCTOR"), m3, ipAddress = ip).response.status) }
        val m4 = api.login(api.user(branch, Role.MANAGER).email)
        assertEquals(429, api.post("/api/v1/invitations", mapOf("email" to email(), "role" to "DOCTOR"), m4, ipAddress = ip).response.status)
    }
}
