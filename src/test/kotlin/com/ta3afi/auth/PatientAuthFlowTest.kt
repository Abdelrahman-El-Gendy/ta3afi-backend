package com.ta3afi.auth

import com.ta3afi.support.CapturedMail
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

class PatientAuthFlowTest : IntegrationTestBase() {
    @Autowired lateinit var api: TestApi
    @Autowired lateinit var mail: CapturedMail
    @Autowired lateinit var jdbc: JdbcTemplate

    @BeforeEach fun branch() { api.newBranch() } // guarantees a branch exists for signup

    private fun signupBody(email: String, extra: Map<String, Any> = emptyMap()) =
        mapOf("email" to email, "password" to TestApi.PASSWORD, "firstName" to "Sara", "lastName" to "Ali", "gender" to "FEMALE") + extra

    private fun otpFor(email: String) = mail.extract(email, "code: (\\S+)")!!

    @Test
    fun `patient signup, OTP, login, refresh rotation and logout`() {
        val email = "p-${UUID.randomUUID()}@example.com"
        val signup = api.post("/api/v1/auth/signup/patient", signupBody(email, mapOf("role" to "MANAGER")))
        assertEquals(201, signup.response.status)
        // a role in the body is ignored: the account is a pending PATIENT
        assertEquals("PATIENT", jdbc.queryForObject("SELECT role FROM users WHERE lower(email) = ?", String::class.java, email))
        assertEquals("PENDING", api.body(signup).get("status").asString())

        // OTP is alphanumeric, 8 chars, and only its hash is in Redis
        val otp = otpFor(email)
        assertTrue(Regex("[A-Z0-9]{8}").matches(otp))

        // cannot log in before verification
        val early = api.post("/api/v1/auth/login", mapOf("email" to email, "password" to TestApi.PASSWORD))
        assertEquals(403, early.response.status)
        assertEquals("account-not-active", api.code(early))

        assertEquals(400, api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to "WRONG123")).response.status)
        assertEquals(204, api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to otp)).response.status)
        // the code is single use
        assertEquals(400, api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to otp)).response.status)

        val login = api.post("/api/v1/auth/login", mapOf("email" to email, "password" to TestApi.PASSWORD))
        assertEquals(200, login.response.status)
        val tokens = api.body(login)
        val access = tokens.get("accessToken").asString()
        val refresh = tokens.get("refreshToken").asString()
        assertEquals(200, api.get("/api/v1/me", access).response.status)
        assertEquals(email, api.body(api.get("/api/v1/me", access)).get("email").asString())

        // rotation: the new pair works, the old refresh token is dead and its reuse kills the session
        val rotated = api.post("/api/v1/auth/refresh", mapOf("refreshToken" to refresh))
        assertEquals(200, rotated.response.status)
        val refresh2 = api.body(rotated).get("refreshToken").asString()
        assertEquals(401, api.post("/api/v1/auth/refresh", mapOf("refreshToken" to refresh)).response.status)
        assertEquals(401, api.post("/api/v1/auth/refresh", mapOf("refreshToken" to refresh2)).response.status)

        // refresh tokens are stored hashed
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE token_hash IN (?, ?)", Long::class.java, refresh, refresh2))

        val fresh = api.body(api.post("/api/v1/auth/login", mapOf("email" to email, "password" to TestApi.PASSWORD))).get("refreshToken").asString()
        assertEquals(204, api.post("/api/v1/auth/logout", mapOf("refreshToken" to fresh)).response.status)
        assertEquals(401, api.post("/api/v1/auth/refresh", mapOf("refreshToken" to fresh)).response.status)
    }

    @Test
    fun `signup answers the same for a registered email and tells the owner by email, weak passwords fail validation`() {
        val email = "dup-${UUID.randomUUID()}@example.com"
        val first = api.post("/api/v1/auth/signup/patient", signupBody(email))
        assertEquals(201, first.response.status)
        assertEquals(0, mail.sent.count { it.to == email && it.subject.contains("already exists") })
        // case-insensitive duplicate: same status and body shape, no second account, the owner is told
        val dup = api.post("/api/v1/auth/signup/patient", signupBody(email.uppercase()))
        assertEquals(201, dup.response.status)
        assertEquals("PENDING", api.body(dup).get("status").asString())
        assertEquals(api.body(first).propertyNames().toSet(), api.body(dup).propertyNames().toSet())
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM users WHERE lower(email) = ?", Long::class.java, email))
        assertEquals(1, mail.sent.count { it.to.equals(email, ignoreCase = true) && it.subject.contains("already exists") })
        val weak = api.post("/api/v1/auth/signup/patient", signupBody("w-${UUID.randomUUID()}@example.com") + mapOf("password" to "short"))
        assertEquals(400, weak.response.status)
        assertNotNull(api.body(weak).get("errors"))
    }

    @Test
    fun `too many wrong OTPs destroy the code`() {
        val email = "otp-${UUID.randomUUID()}@example.com"
        api.post("/api/v1/auth/signup/patient", signupBody(email))
        val otp = otpFor(email)
        repeat(5) { assertEquals(400, api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to "BADCODE$it")).response.status) }
        val sixth = api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to "BADCODE9"))
        // same answer as any wrong code, so verify does not reveal which accounts have a code
        assertEquals(400, sixth.response.status)
        assertEquals("invalid-otp", api.code(sixth))
        val ghost = api.post("/api/v1/auth/verify-otp", mapOf("email" to "nobody-${UUID.randomUUID()}@example.com", "otp" to "BADCODE9"))
        assertEquals(400, ghost.response.status)
        assertEquals("invalid-otp", api.code(ghost))
        // even the right code no longer works; a resend issues a new one
        assertEquals(400, api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to otp)).response.status)
        assertEquals(202, api.post("/api/v1/auth/resend-otp", mapOf("email" to email)).response.status)
        assertEquals(204, api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to otpFor(email))).response.status)
    }

    @Test
    fun `repeated wrong passwords throttle only that address, unknown emails look the same`() {
        val u = api.user(api.newBranch(), com.ta3afi.users.Role.PATIENT)
        val attacker = "203.0.113.10"
        repeat(5) {
            val r = api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to "wrong-password-$it"), ipAddress = attacker)
            assertEquals(401, r.response.status)
        }
        // the attacker's address is now throttled for this account, even with the right password, and sees only a plain 401
        val blocked = api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD), ipAddress = attacker)
        assertEquals(401, blocked.response.status)
        assertEquals("invalid-credentials", api.code(blocked))
        // ... but the real user, from another address, logs in normally (no lock-out abuse)
        assertEquals(200, api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD), ipAddress = "198.51.100.44").response.status)
        // an unknown email answers exactly like a wrong password
        val ghost = api.post("/api/v1/auth/login", mapOf("email" to "nobody-${UUID.randomUUID()}@example.com", "password" to "whatever-password"))
        assertEquals(401, ghost.response.status)
        assertEquals("invalid-credentials", api.code(ghost))
    }

    @Test
    fun `a throttled address is not throttled longer by more attempts, and a good login clears the counter`() {
        val u = api.user(api.newBranch(), com.ta3afi.users.Role.PATIENT)
        val ip = "203.0.113.20"
        repeat(3) { api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to "wrong-password-$it"), ipAddress = ip) }
        assertEquals(200, api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD), ipAddress = ip).response.status)
        // the success reset the counter: five more failures are allowed again before the throttle starts
        repeat(5) { assertEquals(401, api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to "wrong-again-$it"), ipAddress = ip).response.status) }
        assertEquals(401, api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD), ipAddress = ip).response.status)
        // other addresses are never affected
        assertEquals(200, api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD), ipAddress = "198.51.100.77").response.status)
    }

    @Test
    fun `a malformed remote address never causes a 500`() {
        val u = api.user(api.newBranch(), com.ta3afi.users.Role.PATIENT)
        for (bad in listOf("abc", "1.2.3", "999.1.1.1", "::zz", "1.2.3.4.5")) {
            val r = api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD), ipAddress = bad)
            assertEquals(200, r.response.status, bad)
        }
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE user_id = ? AND ip_address IS NOT NULL", Long::class.java, u.id))
        // IPv6 works and is stored
        assertEquals(200, api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD), ipAddress = "2001:db8::7").response.status)
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE user_id = ? AND host(ip_address) = '2001:db8::7'", Long::class.java, u.id))
    }

    @Test
    fun `signup passwords need 12 characters`() {
        val body = { pw: String -> signupBody("pw-${UUID.randomUUID()}@example.com") + mapOf("password" to pw) }
        assertEquals(400, api.post("/api/v1/auth/signup/patient", body("elevenchars")).response.status)
        assertEquals(201, api.post("/api/v1/auth/signup/patient", body("twelve-chars")).response.status)
    }

    @Test
    fun `login stores the client IP on the refresh token`() {
        val u = api.user(api.newBranch(), com.ta3afi.users.Role.PATIENT)
        api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD), ipAddress = "198.51.100.23")
        assertEquals("198.51.100.23", jdbc.queryForObject("SELECT host(ip_address) FROM refresh_tokens WHERE user_id = ?", String::class.java, u.id))
    }

    @Test
    fun `login is rate limited per IP`() {
        val ip = "203.0.113.77"
        var last = 0
        repeat(31) { last = api.post("/api/v1/auth/login", mapOf("email" to "rl$it@example.com", "password" to "wrong-password"), ipAddress = ip).response.status }
        assertEquals(429, last)
    }
}
