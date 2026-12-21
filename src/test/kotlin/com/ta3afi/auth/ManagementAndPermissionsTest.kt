package com.ta3afi.auth

import com.ta3afi.branch.Branch
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestApi
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate

class ManagementAndPermissionsTest : IntegrationTestBase() {
    @Autowired lateinit var api: TestApi
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var jobs: AuthJobs
    @Autowired lateinit var refreshTokens: RefreshTokenRepository

    lateinit var branch: Branch
    lateinit var manager: String
    lateinit var managerId: String

    @BeforeEach fun setUp() {
        branch = api.newBranch()
        val m = api.user(branch, Role.MANAGER)
        managerId = m.id.toString()
        manager = api.login(m.email)
    }

    @Test
    fun `suspend ends sessions, reactivate restores, remove is a soft delete that frees the email`() {
        val u = api.user(branch, Role.DOCTOR)
        val login = api.body(api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD)))
        val refresh = login.get("refreshToken").asString()

        assertEquals(200, api.post("/api/v1/users/${u.id}/suspend", token = manager).response.status)
        assertEquals("account-not-active", api.code(api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD))))
        assertEquals(401, api.post("/api/v1/auth/refresh", mapOf("refreshToken" to refresh)).response.status)
        assertEquals(200, api.post("/api/v1/users/${u.id}/reactivate", token = manager).response.status)
        assertEquals(200, api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD)).response.status)

        assertEquals(204, api.delete("/api/v1/users/${u.id}", manager).response.status)
        // the row is still there (history), but the account is gone for login and the email is free again
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL", Long::class.java, u.id))
        assertEquals(401, api.post("/api/v1/auth/login", mapOf("email" to u.email, "password" to TestApi.PASSWORD)).response.status)
        assertEquals(201, api.post("/api/v1/auth/signup/patient", mapOf("email" to u.email, "password" to TestApi.PASSWORD, "firstName" to "A", "lastName" to "B")).response.status)
    }

    @Test
    fun `managers cannot suspend themselves, other branches are invisible`() {
        assertEquals(409, api.post("/api/v1/users/$managerId/suspend", token = manager).response.status)
        val second = api.user(branch, Role.MANAGER)
        assertEquals(200, api.post("/api/v1/users/${second.id}/suspend", token = manager).response.status) // leaves one manager
        val third = api.user(branch, Role.MANAGER)
        val thirdToken = api.login(third.email)
        assertEquals(204, api.delete("/api/v1/users/${third.id}", manager).response.status)
        assertEquals(401, api.get("/api/v1/me", thirdToken).response.status) // deleted user: the token no longer maps to an account
        val outsider = api.user(api.newBranch(), Role.DOCTOR)
        assertEquals(404, api.post("/api/v1/users/${outsider.id}/suspend", token = manager).response.status)
    }

    @Test
    fun `promote and add manager`() {
        val doctor = api.user(branch, Role.DOCTOR)
        assertEquals(200, api.post("/api/v1/users/${doctor.id}/promote", token = manager).response.status)
        assertEquals("MANAGER", jdbc.queryForObject("SELECT role FROM users WHERE id = ?", String::class.java, doctor.id))
        assertEquals(409, api.post("/api/v1/users/${doctor.id}/promote", token = manager).response.status)

        val email = "new-mgr-${java.util.UUID.randomUUID()}@example.com"
        val created = api.post("/api/v1/users/managers", mapOf("email" to email, "password" to TestApi.PASSWORD, "firstName" to "N", "lastName" to "M"), manager)
        assertEquals(201, created.response.status)
        assertEquals(branch.id.toString(), api.body(created).get("branchId").asString())
        assertEquals(200, api.post("/api/v1/auth/login", mapOf("email" to email, "password" to TestApi.PASSWORD)).response.status)
        assertTrue(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action IN ('USER_PROMOTED','MANAGER_CREATED')", Long::class.java)!! >= 2)
    }

    @Test
    fun `granted permissions work through the custom PermissionEvaluator and revoke is immediate`() {
        val assistant = api.user(branch, Role.ASSISTANT)
        val token = api.login(assistant.email)
        assertEquals(403, api.get("/api/v1/test/equipment", token).response.status)
        assertEquals(204, api.put("/api/v1/users/${assistant.id}/permissions/EQUIPMENT_MANAGE", token = manager).response.status)
        assertEquals(200, api.get("/api/v1/test/equipment", token).response.status) // same token, no re-login
        val mine = api.body(api.get("/api/v1/me/permissions", token))
        assertEquals(1, mine.size())
        assertEquals("EQUIPMENT_MANAGE", mine.get(0).asString())
        assertEquals(204, api.delete("/api/v1/users/${assistant.id}/permissions/EQUIPMENT_MANAGE", manager).response.status)
        assertEquals(403, api.get("/api/v1/test/equipment", token).response.status)
        assertEquals(200, api.get("/api/v1/test/equipment", manager).response.status) // managers hold every permission
        assertEquals(404, api.put("/api/v1/users/${assistant.id}/permissions/NOT_A_PERMISSION", token = manager).response.status)
        assertEquals(400, api.put("/api/v1/users/${api.user(branch, Role.PATIENT).id}/permissions/EQUIPMENT_MANAGE", token = manager).response.status)
        assertTrue(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'PERMISSION_GRANTED' AND entity_id = ?", Long::class.java, assistant.id.toString())!! >= 1)
    }

    @Test
    fun `QR tokens are random, renewable, single active, and resolved only for allowed scanners`() {
        val patient = api.user(branch, Role.PATIENT)
        val patientToken = api.login(patient.email)
        val first = api.body(api.post("/api/v1/me/qr", token = patientToken)).get("token").asString()
        val second = api.body(api.post("/api/v1/me/qr", token = patientToken)).get("token").asString()
        assertTrue(first != second && first.length >= 40)
        assertTrue(!first.contains(patient.email) && !first.contains(patient.id.toString()))
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM user_qr_codes WHERE token_hash = ?", Long::class.java, second))

        // an assistant without PATIENT_CHECKIN cannot scan; with it, can; a renewed token invalidates the old one
        val assistant = api.user(branch, Role.ASSISTANT)
        val assistantToken = api.login(assistant.email)
        assertEquals(403, api.post("/api/v1/qr/resolve", mapOf("token" to second), assistantToken).response.status)
        api.put("/api/v1/users/${assistant.id}/permissions/PATIENT_CHECKIN", token = manager)
        val ok = api.post("/api/v1/qr/resolve", mapOf("token" to second), assistantToken)
        assertEquals(200, ok.response.status)
        assertEquals(patient.id.toString(), api.body(ok).get("userId").asString())
        assertEquals(404, api.post("/api/v1/qr/resolve", mapOf("token" to first), assistantToken).response.status)
        assertEquals(200, api.post("/api/v1/qr/resolve", mapOf("token" to second), manager).response.status)

        // expired tokens fail, and a scanner from another branch cannot resolve it
        jdbc.update("UPDATE user_qr_codes SET expires_at = now() - interval '1 second' WHERE user_id = ?", patient.id)
        assertEquals(404, api.post("/api/v1/qr/resolve", mapOf("token" to second), manager).response.status)
        val third = api.body(api.post("/api/v1/me/qr", token = patientToken)).get("token").asString()
        val otherManager = api.login(api.user(api.newBranch(), Role.MANAGER).email)
        assertEquals(404, api.post("/api/v1/qr/resolve", mapOf("token" to third), otherManager).response.status)
    }

    @Test
    fun `scheduled jobs expire lapsed invitations and delete old refresh tokens`() {
        val email = "job-${java.util.UUID.randomUUID()}@example.com"
        val inv = api.body(api.post("/api/v1/invitations", mapOf("email" to email, "role" to "DOCTOR"), manager)).get("invitation").get("id").asString()
        jdbc.update("UPDATE invitations SET expires_at = now() - interval '1 hour' WHERE id = ?::uuid", inv)
        jobs.expireInvitations()
        assertTrue(jdbc.queryForObject("SELECT expired_at IS NOT NULL FROM invitations WHERE id = ?::uuid", Boolean::class.java, inv)!!)
        assertEquals(201, api.post("/api/v1/invitations", mapOf("email" to email, "role" to "DOCTOR"), manager).response.status) // email is free again

        val u = api.user(branch, Role.PATIENT)
        refreshTokens.save(RefreshToken(userId = u.id!!, familyId = java.util.UUID.randomUUID(), tokenHash = "old-${java.util.UUID.randomUUID()}", expiresAt = java.time.Instant.now().minusSeconds(10L * 86400)))
        val fresh = refreshTokens.save(RefreshToken(userId = u.id!!, familyId = java.util.UUID.randomUUID(), tokenHash = "new-${java.util.UUID.randomUUID()}", expiresAt = java.time.Instant.now().plusSeconds(86400)))
        jdbc.update("UPDATE shedlock SET lock_until = timestamp '2000-01-01' WHERE name = 'cleanupRefreshTokens'") // the job holds its lock for 30s after a run
        jobs.cleanupRefreshTokens()
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE user_id = ?", Long::class.java, u.id))
        assertEquals(fresh.id, jdbc.queryForObject("SELECT id FROM refresh_tokens WHERE user_id = ?", java.util.UUID::class.java, u.id))
    }

    @Test
    fun `cleanup deletes a whole expired rotation chain in one run and keeps live tokens`() {
        val u = api.user(branch, Role.PATIENT)
        val old = java.time.Instant.now().minusSeconds(10L * 86400)
        val family = java.util.UUID.randomUUID()
        fun row(hash: String, expires: java.time.Instant, next: RefreshToken? = null) =
            refreshTokens.saveAndFlush(RefreshToken(userId = u.id!!, familyId = family, tokenHash = "$hash-${java.util.UUID.randomUUID()}", expiresAt = expires, replacedById = next?.id))
        // t1 -> t2 -> t3 -> live (the oldest three are expired, the last one is current)
        val live = row("live", java.time.Instant.now().plusSeconds(86400))
        val t3 = row("t3", old.plusSeconds(3), live)
        val t2 = row("t2", old.plusSeconds(2), t3)
        row("t1", old.plusSeconds(1), t2)
        jdbc.update("UPDATE shedlock SET lock_until = timestamp '2000-01-01' WHERE name = 'cleanupRefreshTokens'") // the job holds its lock for 30s after a run
        jobs.cleanupRefreshTokens()
        assertEquals(listOf(live.id), jdbc.query("SELECT id FROM refresh_tokens WHERE user_id = ?", { rs, _ -> rs.getObject(1, java.util.UUID::class.java) }, u.id))
    }

    @Test
    fun `a suspended manager loses manager rights at once, even with a valid access token`() {
        val other = api.user(branch, Role.MANAGER)
        val otherToken = api.login(other.email)
        assertEquals(200, api.get("/api/v1/users", otherToken).response.status)
        assertEquals(200, api.get("/api/v1/test/equipment", otherToken).response.status)
        assertEquals(200, api.post("/api/v1/users/${other.id}/suspend", token = manager).response.status)
        assertEquals(401, api.get("/api/v1/users", otherToken).response.status)
        assertEquals(401, api.post("/api/v1/invitations", mapOf("email" to "late-${java.util.UUID.randomUUID()}@example.com", "role" to "DOCTOR"), otherToken).response.status)
        assertEquals(403, api.get("/api/v1/test/equipment", otherToken).response.status) // the permission evaluator checks the database too
        assertEquals(200, api.post("/api/v1/users/${other.id}/reactivate", token = manager).response.status)
        assertEquals(200, api.get("/api/v1/users", otherToken).response.status)
    }

    @Test
    fun `only doctors and assistants can be promoted, and promotion closes links and revokes grants`() {
        assertEquals(409, api.post("/api/v1/users/${api.user(branch, Role.PATIENT).id}/promote", token = manager).response.status)
        assertEquals(409, api.post("/api/v1/users/${api.user(branch, Role.DOCTOR, com.ta3afi.users.UserStatus.PENDING).id}/promote", token = manager).response.status)

        val doctor = api.user(branch, Role.DOCTOR)
        val assistant = api.user(branch, Role.ASSISTANT)
        assertEquals(200, api.put("/api/v1/doctors/${doctor.id}/assistant", mapOf("assistantId" to assistant.id.toString()), manager).response.status)
        assertEquals(204, api.put("/api/v1/users/${doctor.id}/permissions/EQUIPMENT_MANAGE", token = manager).response.status)
        assertEquals(200, api.post("/api/v1/users/${doctor.id}/promote", token = manager).response.status)
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM doctor_assistants WHERE doctor_id = ? AND unassigned_at IS NULL", Long::class.java, doctor.id))
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM user_permissions WHERE user_id = ? AND revoked_at IS NULL", Long::class.java, doctor.id))
        // the audit row says what changed
        val details = jdbc.queryForObject("SELECT details::text FROM audit_log WHERE action = 'USER_PROMOTED' AND entity_id = ?", String::class.java, doctor.id.toString())!!
        assertTrue(details.contains("\"fromRole\": \"DOCTOR\"") && details.contains("\"toRole\": \"MANAGER\"") && details.contains("\"assistantLinksClosed\": 1") && details.contains("\"permissionsRevoked\": 1"), details)
        // grants record which permission and who
        val granted = jdbc.queryForObject("SELECT details::text FROM audit_log WHERE action = 'PERMISSION_GRANTED' AND entity_id = ?", String::class.java, doctor.id.toString())!!
        assertTrue(granted.contains("EQUIPMENT_MANAGE") && granted.contains("DOCTOR"), granted)
    }

    @Test
    fun `approve and suspend audit rows carry before and after status, with no secrets`() {
        val u = api.user(branch, Role.DOCTOR)
        api.post("/api/v1/users/${u.id}/suspend", token = manager)
        val details = jdbc.queryForObject("SELECT details::text FROM audit_log WHERE action = 'USER_SUSPENDED' AND entity_id = ?", String::class.java, u.id.toString())!!
        assertTrue(details.contains("\"fromStatus\": \"VERIFIED\"") && details.contains("\"toStatus\": \"SUSPENDED\""), details)
        val created = api.post("/api/v1/users/managers", mapOf("email" to "audit-${java.util.UUID.randomUUID()}@example.com", "password" to "super-secret-pass-123", "firstName" to "A", "lastName" to "B"), manager)
        assertEquals(201, created.response.status)
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE details::text LIKE '%super-secret-pass-123%'", Long::class.java))
    }

    @Test
    fun `manager passwords need 12 characters`() {
        val body = mapOf("email" to "short-${java.util.UUID.randomUUID()}@example.com", "firstName" to "A", "lastName" to "B")
        assertEquals(400, api.post("/api/v1/users/managers", body + mapOf("password" to "elevenchars"), manager).response.status)
        assertEquals(201, api.post("/api/v1/users/managers", body + mapOf("password" to "twelve-chars"), manager).response.status)
    }

    @Test
    fun `suspending or removing a user revokes their push tokens, and a suspended user cannot read grants or create QR tokens`() {
        val doctor = api.user(branch, Role.DOCTOR)
        val token = api.login(doctor.email)
        val fcm = "fcm-${java.util.UUID.randomUUID()}"
        assertEquals(204, api.post("/api/v1/me/devices", mapOf("fcmToken" to fcm, "platform" to "IOS"), token).response.status)
        assertEquals(200, api.get("/api/v1/me/permissions", token).response.status)
        assertEquals(200, api.post("/api/v1/me/qr", token = token).response.status)
        assertEquals(200, api.post("/api/v1/users/${doctor.id}/suspend", token = manager).response.status)
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM device_tokens WHERE user_id = ? AND revoked_at IS NULL", Long::class.java, doctor.id))
        assertEquals(401, api.get("/api/v1/me/permissions", token).response.status)
        assertEquals(401, api.post("/api/v1/me/qr", token = token).response.status)
        assertEquals(401, api.post("/api/v1/me/devices", mapOf("fcmToken" to fcm, "platform" to "IOS"), token).response.status)

        val other = api.user(branch, Role.ASSISTANT)
        val otherToken = api.login(other.email)
        val fcm2 = "fcm-${java.util.UUID.randomUUID()}"
        api.post("/api/v1/me/devices", mapOf("fcmToken" to fcm2, "platform" to "ANDROID"), otherToken)
        assertEquals(204, api.delete("/api/v1/users/${other.id}", manager).response.status)
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM device_tokens WHERE user_id = ? AND revoked_at IS NULL", Long::class.java, other.id))
    }

    @Test
    fun `the permission catalog needs a live manager account`() {
        val m2 = api.user(branch, Role.MANAGER)
        val t2 = api.login(m2.email)
        assertEquals(200, api.get("/api/v1/permissions", t2).response.status)
        api.post("/api/v1/users/${m2.id}/suspend", token = manager)
        assertEquals(401, api.get("/api/v1/permissions", t2).response.status)
    }
}
