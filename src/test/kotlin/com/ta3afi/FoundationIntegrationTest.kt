package com.ta3afi

import com.ta3afi.branch.Branch
import com.ta3afi.branch.BranchRepository
import com.ta3afi.common.ratelimit.RateLimiter
import com.ta3afi.support.AuditedProbe
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestTokens
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.options
import java.time.Duration
import java.util.UUID

class FoundationIntegrationTest : IntegrationTestBase() {

    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var tokens: TestTokens
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var branches: BranchRepository
    @Autowired lateinit var rateLimiter: RateLimiter
    @Autowired lateinit var probe: AuditedProbe

    // ---- database ----

    @Test
    fun `all five migrations apply and Hibernate validates the Branch entity`() {
        val applied = jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success", Long::class.java)
        assertTrue(applied!! >= 5L, "V1..V5 must all be applied")
        val versions = jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success", String::class.java)
        assertTrue(versions.containsAll(listOf("1", "2", "3", "4", "5")))
        val branch = branches.save(Branch(name = "Test Branch"))
        assertTrue(branch.createdAt != null && branch.updatedAt != null)
        assertEquals("EGP", branches.findById(branch.id!!).get().currency)
    }

    @Test
    fun `audit log is append-only`() {
        jdbc.update("INSERT INTO audit_log (action, entity_type) VALUES ('X', 'Y')")
        val ex = assertThrows<Exception> { jdbc.update("DELETE FROM audit_log") }
        assertTrue(ex.message!!.contains("append-only"))
    }

    @Test
    fun `audited method writes an audit_log row`() {
        probe.run()
        val n = jdbc.queryForObject(
            "SELECT count(*) FROM audit_log WHERE action = 'PROBE_RAN' AND entity_type = 'PROBE' AND entity_id = 'probe-42'",
            Long::class.java,
        )
        assertTrue(n!! >= 1)
    }

    // ---- web / security ----

    @Test
    fun `health is public and other actuator endpoints are not reachable`() {
        mvc.get("/actuator/health").andExpect { status { isOk() }; jsonPath("$.status") { value("UP") } }
        mvc.get("/actuator/env").andExpect { status { isUnauthorized() } }
        mvc.get("/actuator/env") { header(HttpHeaders.AUTHORIZATION, tokens.bearer("MANAGER")) }
            .andExpect { status { isForbidden() } }
    }

    @Test
    fun `missing or bad token gives a 401 problem+json`() {
        mvc.get("/api/v1/branches/current").andExpect {
            status { isUnauthorized() }
            content { contentTypeCompatibleWith("application/problem+json") }
            jsonPath("$.code") { value("unauthorized") }
        }
        mvc.get("/api/v1/branches/current") { header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt") }
            .andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `listing branches is MANAGER only`() {
        for (role in listOf("DOCTOR", "ASSISTANT", "PATIENT")) {
            mvc.get("/api/v1/branches") { header(HttpHeaders.AUTHORIZATION, tokens.bearer(role)) }
                .andExpect { status { isForbidden() }; jsonPath("$.code") { value("forbidden") } }
        }
        mvc.get("/api/v1/branches?page=0&size=5") { header(HttpHeaders.AUTHORIZATION, tokens.bearer("MANAGER")) }
            .andExpect { status { isOk() }; jsonPath("$.items") { isArray() }; jsonPath("$.page") { value(0) } }
    }

    @Test
    fun `current branch is readable by every authenticated role`() {
        val branch = branches.save(Branch(name = "Current Branch"))
        for (role in listOf("MANAGER", "DOCTOR", "ASSISTANT", "PATIENT")) {
            mvc.get("/api/v1/branches/current") { header(HttpHeaders.AUTHORIZATION, tokens.bearer(role, branch.id)) }
                .andExpect { status { isOk() }; jsonPath("$.name") { value("Current Branch") } }
        }
    }

    @Test
    fun `unknown branch in token gives a localized 404`() {
        val auth = tokens.bearer("PATIENT", UUID.randomUUID())
        mvc.get("/api/v1/branches/current") { header(HttpHeaders.AUTHORIZATION, auth); header(HttpHeaders.ACCEPT_LANGUAGE, "en") }
            .andExpect { status { isNotFound() }; jsonPath("$.title") { value("Not found") } }
        mvc.get("/api/v1/branches/current") { header(HttpHeaders.AUTHORIZATION, auth); header(HttpHeaders.ACCEPT_LANGUAGE, "ar") }
            .andExpect { status { isNotFound() }; jsonPath("$.title") { value("غير موجود") } }
    }

    @Test
    fun `page size is capped at 100`() {
        mvc.get("/api/v1/branches?size=5000") { header(HttpHeaders.AUTHORIZATION, tokens.bearer("MANAGER")) }
            .andExpect { status { isOk() }; jsonPath("$.size") { value(100) } }
    }

    @Test
    fun `CORS allows the configured origin only`() {
        mvc.options("/api/v1/branches/current") {
            header(HttpHeaders.ORIGIN, "http://localhost:3000")
            header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
        }.andExpect { status { isOk() }; header { string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:3000") } }
        mvc.options("/api/v1/branches/current") {
            header(HttpHeaders.ORIGIN, "http://evil.example")
            header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
        }.andExpect { status { isForbidden() } }
    }

    // ---- redis ----

    @Test
    fun `rate limiter blocks after the limit and reports retry-after`() {
        val subject = UUID.randomUUID().toString()
        repeat(3) { assertTrue(rateLimiter.tryAcquire("test", subject, 3, Duration.ofSeconds(60)).allowed) }
        val blocked = rateLimiter.tryAcquire("test", subject, 3, Duration.ofSeconds(60))
        assertFalse(blocked.allowed)
        assertTrue(blocked.retryAfterSeconds in 1..60)
    }
}
