package com.ta3afi.auth

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.ta3afi.branch.Branch
import com.ta3afi.support.CapturedMail
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestApi
import com.ta3afi.users.Role
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MvcResult
import java.util.UUID

/**
 * Runs the sensitive flows (OTP, invitation code, login, refresh, failures) while capturing every log line
 * and every error response, then checks that no secret value appears in any of them.
 */
class SecretsNotLoggedTest : IntegrationTestBase() {
    @Autowired lateinit var api: TestApi
    @Autowired lateinit var mail: CapturedMail

    private val appender = ListAppender<ILoggingEvent>()
    private val root get() = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
    private val responses = mutableListOf<String>()
    private lateinit var branch: Branch

    @BeforeEach fun attach() {
        branch = api.newBranch()
        appender.start()
        root.addAppender(appender)
    }

    @AfterEach fun detach() { root.detachAppender(appender); appender.stop() }

    private fun track(r: MvcResult): MvcResult { responses += r.response.contentAsString; return r }

    @Test
    fun `OTPs, invitation codes, tokens and passwords never reach logs or error bodies`() {
        val managerEmail = api.user(branch, Role.MANAGER).email
        val manager = api.login(managerEmail)

        // patient: signup, wrong and right OTP, login, refresh, wrong password, bad refresh
        val email = "log-${UUID.randomUUID()}@example.com"
        val password = "Sup3r-secret-pass-${UUID.randomUUID()}"
        track(api.post("/api/v1/auth/signup/patient", mapOf("email" to email, "password" to password, "firstName" to "A", "lastName" to "B")))
        val otp = mail.extract(email, "code: (\\S+)")!!
        track(api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to "WRONGCODE")))
        track(api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to otp)))
        track(api.post("/api/v1/auth/login", mapOf("email" to email, "password" to "not-the-password-123")))
        val login = track(api.post("/api/v1/auth/login", mapOf("email" to email, "password" to password)))
        val access = api.body(login).get("accessToken").asString()
        val refresh = api.body(login).get("refreshToken").asString()
        val rotated = track(api.post("/api/v1/auth/refresh", mapOf("refreshToken" to refresh)))
        val refresh2 = api.body(rotated).get("refreshToken").asString()
        track(api.post("/api/v1/auth/refresh", mapOf("refreshToken" to refresh))) // reuse: whole family revoked
        track(api.post("/api/v1/auth/refresh", mapOf("refreshToken" to "garbage-token")))

        // staff: invitation code, signup with a wrong then the right code, approval link OTP
        val staffEmail = "st-${UUID.randomUUID()}@example.com"
        val inv = track(api.post("/api/v1/invitations", mapOf("email" to staffEmail, "role" to "ASSISTANT"), manager))
        val code = api.body(inv).get("code").asString()
        val staffBody = mapOf(
            "email" to staffEmail, "password" to password, "firstName" to "S", "lastName" to "T",
            "seniority" to "SENIOR", "shiftStart" to "09:00:00", "shiftEnd" to "17:00:00", "joinDate" to "2026-01-10",
        )
        track(api.post("/api/v1/auth/signup/staff", staffBody + mapOf("invitationCode" to "WRONGCODE123")))
        val staffId = api.body(track(api.post("/api/v1/auth/signup/staff", staffBody + mapOf("invitationCode" to code)))).get("userId").asString()
        track(api.post("/api/v1/approvals/$staffId/approve", token = manager))
        val approvalOtp = mail.extract(staffEmail, "otp=([A-Z0-9]{8})")!!
        track(api.post("/api/v1/auth/verify-otp", mapOf("email" to staffEmail, "otp" to approvalOtp)))
        // a manager created with a password
        val createdPw = "Created-manager-pw-${UUID.randomUUID()}"
        track(api.post("/api/v1/users/managers", mapOf("email" to "m-${UUID.randomUUID()}@example.com", "password" to createdPw, "firstName" to "M", "lastName" to "N"), manager))

        val secrets = mapOf(
            "patient OTP" to otp, "approval OTP" to approvalOtp, "invitation code" to code,
            "password" to password, "created manager password" to createdPw,
            "access token" to access, "refresh token" to refresh, "rotated refresh token" to refresh2, "manager token" to manager,
        )
        assertFalse(appender.list.isEmpty(), "the capture must actually see log lines")
        val logs = appender.list.joinToString("\n") { it.formattedMessage + (it.throwableProxy?.message ?: "") }
        for ((name, value) in secrets) {
            assertFalse(logs.contains(value), "$name found in the logs")
            // error bodies may never echo a secret; a successful login body legitimately holds tokens, so only check failures
        }
        val errorBodies = responses.filter { it.contains("\"status\":4") || it.contains("\"status\":5") }.joinToString("\n")
        for ((name, value) in secrets) assertFalse(errorBodies.contains(value), "$name found in an error body")
        assertEquals(true, errorBodies.isNotEmpty()) // the failures above really produced error bodies
    }
}
