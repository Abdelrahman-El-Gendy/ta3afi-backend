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
import java.util.UUID

@TestPropertySource(
    properties = [
        "ta3afi.seed.enabled=true",
        "ta3afi.seed.branch-name=Seeded Branch",
        "ta3afi.seed.manager-email=First.Manager@example.com",
        "ta3afi.seed.manager-password=a-long-test-password",
    ],
)
class ManagerSeedIntegrationTest : IntegrationTestBase() {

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
        // The seed reuses an existing branch, or creates one from SEED_BRANCH_NAME on an empty database.
        val branches = jdbc.queryForObject("SELECT count(*) FROM branches WHERE id = ?", Long::class.java, row["branch_id"])
        assertEquals(1L, branches)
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
    fun `running the seed again does nothing when a manager exists`() {
        val before = jdbc.queryForObject("SELECT count(*) FROM users WHERE role = 'MANAGER'", Long::class.java)
        seed.run(org.springframework.boot.DefaultApplicationArguments())
        assertEquals(before, jdbc.queryForObject("SELECT count(*) FROM users WHERE role = 'MANAGER'", Long::class.java))
    }

    @Test
    fun `a password shorter than 12 characters is refused before anything is written`() {
        val weak = props.copy(seed = props.seed.copy(managerPassword = "short"))
        val guarded = ManagerSeed(weak, io.mockk.mockk(), io.mockk.mockk(), io.mockk.mockk(), io.mockk.mockk(), io.mockk.mockk())
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { guarded.run(org.springframework.boot.DefaultApplicationArguments()) }
    }
}
