package com.ta3afi

import com.nimbusds.jose.jwk.source.ImmutableSecret
import com.ta3afi.branch.Branch
import com.ta3afi.branch.BranchRepository
import com.ta3afi.common.audit.SensitiveAccess
import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.ratelimit.RateLimiter
import com.ta3afi.support.AuditedTxProbe
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestTokens
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

/** Phase 01 review follow-ups: error format, OpenAPI, JWT negatives, audit/log tables, rate limiter repair. */
@org.springframework.context.annotation.Import(com.ta3afi.support.TestBeans::class)
class FoundationHardeningTest : IntegrationTestBase() {
    @Autowired lateinit var mvc: org.springframework.test.web.servlet.MockMvc
    @Autowired lateinit var json: tools.jackson.databind.json.JsonMapper
    @Autowired lateinit var tokens: TestTokens
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var redis: StringRedisTemplate
    @Autowired lateinit var limiter: RateLimiter
    @Autowired lateinit var props: AppProperties
    @Autowired lateinit var sensitive: SensitiveAccess
    @Autowired lateinit var txProbe: AuditedTxProbe
    @Autowired lateinit var branches: BranchRepository

    /** Tiny MockMvc wrapper (the shared test client arrives with Phase 2). */
    private inner class Api {
        fun call(method: String, path: String, token: String? = null, lang: String = "en"): org.springframework.test.web.servlet.MvcResult {
            val req = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .request(org.springframework.http.HttpMethod.valueOf(method), path)
                .header(org.springframework.http.HttpHeaders.ACCEPT_LANGUAGE, lang)
            if (token != null) req.header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer $token")
            return mvc.perform(req).andReturn()
        }
        fun get(path: String, token: String? = null) = call("GET", path, token)
        fun body(r: org.springframework.test.web.servlet.MvcResult) = json.readTree(r.response.contentAsString.ifBlank { "{}" })
        fun code(r: org.springframework.test.web.servlet.MvcResult) = body(r).get("code")?.asString()
    }
    private val api = Api()

    // ---------------------------------------------------------------- errors

    @Test
    fun `built-in MVC errors are localized problem+json with code and timestamp`() {
        val manager = tokens.token("MANAGER")
        val notFound = api.call("GET", "/api/v1/does-not-exist", manager, "en")
        assertEquals(404, notFound.response.status)
        assertEquals("not-found", api.code(notFound))
        assertNotNull(api.body(notFound).get("timestamp"))
        assertEquals("Not found", api.body(notFound).get("title").asString())

        val wrongMethod = api.call("DELETE", "/api/v1/branches/current", manager, "ar")
        assertEquals(405, wrongMethod.response.status)
        assertEquals("method-not-allowed", api.code(wrongMethod))
        assertEquals("الطريقة غير مسموحة", api.body(wrongMethod).get("title").asString())
    }

    @Test
    fun `unexpected exceptions give a generic 500 without internals`() {
        val r = api.get("/api/v1/test/boom", tokens.token("MANAGER"))
        assertEquals(500, r.response.status)
        assertEquals("internal", api.code(r))
        val text = r.response.contentAsString
        assertFalse(text.contains("secret internal detail") || text.contains("IllegalStateException") || text.contains("at com.ta3afi"))
    }

    // --------------------------------------------------------------- OpenAPI

    @Test
    fun `OpenAPI documents page, size and sort for the branches list and the bearer scheme`() {
        val doc = api.body(api.get("/v3/api-docs"))
        val names = doc.get("paths").get("/api/v1/branches").get("get").get("parameters").values().map { it.get("name").asString() }
        assertTrue(names.containsAll(listOf("page", "size", "sort")), "parameters were $names")
        assertFalse("pageable" in names)
        assertNotNull(doc.get("components").get("securitySchemes").get("bearer"))
        assertEquals("Ta3afi API", doc.get("info").get("title").asString())
    }

    // ------------------------------------------------------------------ JWT

    private fun jwtWith(secret: String, issuer: String, ttlSeconds: Long): String {
        val encoder = NimbusJwtEncoder(ImmutableSecret(SecretKeySpec(secret.toByteArray(), "HmacSHA256")))
        val now = Instant.now()
        val claims = JwtClaimsSet.builder().issuer(issuer).subject(UUID.randomUUID().toString())
            .issuedAt(now.minusSeconds(600)).expiresAt(now.plusSeconds(ttlSeconds)).claim("role", "MANAGER").build()
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).tokenValue
    }

    @Test
    fun `expired, wrong issuer, wrong signature and alg none tokens are all 401`() {
        val good = "test-secret-test-secret-test-secret-123456"
        val b64 = { s: String -> Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray()) }
        val unsigned = "${b64("""{"alg":"none"}""")}.${b64("""{"iss":"${props.jwt.issuer}","sub":"${UUID.randomUUID()}","role":"MANAGER","exp":${Instant.now().epochSecond + 600}}""")}."
        val cases = mapOf(
            "valid control" to (jwtWith(good, props.jwt.issuer, 300) to 200),
            "expired" to (jwtWith(good, props.jwt.issuer, -300) to 401),
            "wrong issuer" to (jwtWith(good, "someone-else", 300) to 401),
            "wrong signature" to (jwtWith("another-secret-another-secret-another-123", props.jwt.issuer, 300) to 401),
            "alg none" to (unsigned to 401),
        )
        for ((name, c) in cases) {
            assertEquals(c.second, api.get("/api/v1/branches", c.first).response.status, name)
        }
    }

    // ------------------------------------------------------- audit + log tables

    @Test
    fun `audit_log rejects UPDATE too`() {
        jdbc.update("INSERT INTO audit_log (action, entity_type, entity_id) VALUES ('U', 'T', 'upd-1')")
        val ex = assertThrows<Exception> { jdbc.update("UPDATE audit_log SET action = 'TAMPERED' WHERE entity_id = 'upd-1'") }
        assertTrue(ex.message!!.contains("append-only"))
    }

    @Test
    fun `sensitive access reads are recorded and the log is append-only`() {
        val actor = UUID.randomUUID()
        val patient = UUID.randomUUID()
        val branch = branches.save(Branch(name = "Sensitive ${UUID.randomUUID()}"))
        val jwt = Jwt.withTokenValue("t").header("alg", "HS256").subject(actor.toString()).claim("branch_id", branch.id.toString()).build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
        try {
            sensitive.record(patient, "HEALTH_PROFILE", "res-1")
        } finally {
            SecurityContextHolder.clearContext()
        }
        val row = jdbc.queryForMap("SELECT * FROM sensitive_access_log WHERE patient_id = ?", patient)
        assertEquals(actor, row["actor_user_id"])
        assertEquals("HEALTH_PROFILE", row["resource_type"])
        assertEquals(branch.id, row["branch_id"])
        assertTrue(assertThrows<Exception> { jdbc.update("UPDATE sensitive_access_log SET resource_type = 'X' WHERE patient_id = ?", patient) }.message!!.contains("append-only"))
        assertTrue(assertThrows<Exception> { jdbc.update("DELETE FROM sensitive_access_log WHERE patient_id = ?", patient) }.message!!.contains("append-only"))
    }

    @Test
    fun `an audit row rolls back with its business transaction`() {
        txProbe.runAndRollBack()
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = 'tx-rollback'", Long::class.java))
    }

    // ----------------------------------------------------------- rate limiter

    @Test
    fun `a counter key that lost its TTL is repaired instead of blocking forever`() {
        val subject = UUID.randomUUID().toString()
        redis.opsForValue().set("rl:test-ttl:$subject", "99") // simulates a crash between INCR and EXPIRE
        assertEquals(-1L, redis.getExpire("rl:test-ttl:$subject"))
        val d = limiter.tryAcquire("test-ttl", subject, 5, Duration.ofSeconds(30))
        assertFalse(d.allowed)
        assertTrue(redis.getExpire("rl:test-ttl:$subject") in 1..30)
        assertTrue(d.retryAfterSeconds in 1..30)
    }

    // ------------------------------------------------------------- soft delete

    @Test
    fun `soft-deleted branches are not listed`() {
        val live = branches.save(Branch(name = "Live ${UUID.randomUUID()}"))
        val gone = branches.save(Branch(name = "Gone ${UUID.randomUUID()}", deletedAt = Instant.now()))
        val ids = api.body(api.get("/api/v1/branches?size=100", tokens.token("MANAGER"))).get("items").values().map { it.get("id").asString() }
        assertTrue(live.id.toString() in ids)
        assertFalse(gone.id.toString() in ids)
    }
}
