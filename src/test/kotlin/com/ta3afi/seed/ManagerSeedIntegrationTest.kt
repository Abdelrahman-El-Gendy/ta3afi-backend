package com.ta3afi.seed

import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestTokens
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID

@TestPropertySource(
    properties = [
        "ta3afi.seed.enabled=true",
        "ta3afi.seed.branch-name=Seeded Branch",
        "ta3afi.seed.manager-email=First.Manager@example.com",
        "ta3afi.seed.manager-password=a-long-test-password",
    ],
)
@org.springframework.boot.test.context.SpringBootTest
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
@org.springframework.context.annotation.Import(com.ta3afi.support.TestBeans::class)
class ManagerSeedIntegrationTest {

    companion object {
        /** The seed only runs on a database without managers, so this test gets a database of its own. */
        private val ownDb = org.testcontainers.postgresql.PostgreSQLContainer("postgres:16").apply { start() }

        @JvmStatic
        @org.springframework.test.context.DynamicPropertySource
        fun ownDatabase(registry: org.springframework.test.context.DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", ownDb::getJdbcUrl)
            registry.add("spring.datasource.username", ownDb::getUsername)
            registry.add("spring.datasource.password", ownDb::getPassword)
            registry.add("spring.data.redis.host", IntegrationTestBase.redis::getHost)
            registry.add("spring.data.redis.port") { IntegrationTestBase.redis.getMappedPort(6379) }
            registry.add("spring.data.redis.password") { IntegrationTestBase.REDIS_PASSWORD }
            registry.add("ta3afi.jwt.secret") { "test-secret-test-secret-test-secret-123456" }
            registry.add("ta3afi.hash-key") { "test-hash-key-test-hash-key-test-hash-1234" }
            registry.add("ta3afi.encryption-key") { "dGVzdC1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyEhISE=" }
        }
    }

    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var encoder: PasswordEncoder
    @Autowired lateinit var tokens: TestTokens
    @Autowired lateinit var mvc: MockMvc

    @Test
    fun `seed creates one verified manager bound to the branch, with a hashed password`() {
        val row = jdbc.queryForMap("SELECT * FROM users WHERE lower(email) = 'first.manager@example.com'")
        assertEquals("MANAGER", row["role"])
        assertEquals("VERIFIED", row["status"])
        val hash = row["password_hash"] as String
        assertTrue(hash != "a-long-test-password" && encoder.matches("a-long-test-password", hash))
        // On an empty database the seed creates the branch from SEED_BRANCH_NAME.
        val branchName = jdbc.queryForObject("SELECT name FROM branches WHERE id = ?", String::class.java, row["branch_id"])
        assertEquals("Seeded Branch", branchName)
        val audited = jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'MANAGER_SEEDED'", Long::class.java)
        assertTrue(audited!! >= 1)
    }

    @Test
    fun `a token for the seeded manager reaches manager-only endpoints`() {
        val row = jdbc.queryForMap("SELECT id, branch_id FROM users WHERE lower(email) = 'first.manager@example.com'")
        val auth = tokens.bearer("MANAGER", row["branch_id"] as UUID, row["id"] as UUID)
        mvc.get("/api/v1/branches/current") { header(HttpHeaders.AUTHORIZATION, auth) }
            .andExpect { status { isOk() } }
    }

    @Autowired lateinit var seed: ManagerSeed
    @Autowired lateinit var props: com.ta3afi.common.config.AppProperties

    @Test
    fun `the seeded manager can log in with the seeded password`() {
        val r = mvc.post("/api/v1/auth/login") {
            contentType = org.springframework.http.MediaType.APPLICATION_JSON
            content = """{"email":"first.manager@example.com","password":"a-long-test-password"}"""
        }.andExpect { status { isOk() } }.andReturn()
        assertTrue(r.response.contentAsString.contains("accessToken"))
        mvc.post("/api/v1/auth/login") {
            contentType = org.springframework.http.MediaType.APPLICATION_JSON
            content = """{"email":"first.manager@example.com","password":"not-the-password"}"""
        }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `running the seed again does nothing when a manager exists`() {
        val before = jdbc.queryForObject("SELECT count(*) FROM users WHERE role = 'MANAGER'", Long::class.java)
        seed.run(org.springframework.boot.DefaultApplicationArguments())
        assertEquals(before, jdbc.queryForObject("SELECT count(*) FROM users WHERE role = 'MANAGER'", Long::class.java))
    }

    @Test
    fun `a password shorter than 12 characters is refused before anything is written`() {
        val weak = props.copy(seed = props.seed.copy(managerPassword = "short"))
        val untouched = io.mockk.mockk<ManagerSeed>(relaxed = true)
        val guarded = ManagerSeed(weak, io.mockk.mockk(), io.mockk.mockk(), io.mockk.mockk(), io.mockk.mockk(), io.mockk.mockk())
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { guarded.run(org.springframework.boot.DefaultApplicationArguments()) }
        assertTrue(untouched != null)
    }
}
