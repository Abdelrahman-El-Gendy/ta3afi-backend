package com.ta3afi.auth

import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestApi
import com.ta3afi.users.Role
import com.ta3afi.users.UserStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate

/** A manager only ever sees and changes their own branch; another branch's ids answer 404, as if they did not exist. */
class CrossBranchTest : IntegrationTestBase() {
    @Autowired lateinit var api: TestApi
    @Autowired lateinit var jdbc: JdbcTemplate

    @Test
    fun `a manager of another branch cannot touch invitations, approvals, permissions or assistant links`() {
        val home = api.newBranch()
        val away = api.newBranch()
        val homeManager = api.login(api.user(home, Role.MANAGER).email)
        val awayManager = api.login(api.user(away, Role.MANAGER).email)

        val invitationId = api.body(api.post("/api/v1/invitations", mapOf("email" to "x-${java.util.UUID.randomUUID()}@example.com", "role" to "DOCTOR"), homeManager)).get("invitation").get("id").asString()
        assertEquals(404, api.delete("/api/v1/invitations/$invitationId", awayManager).response.status)
        assertEquals(0, api.body(api.get("/api/v1/invitations", awayManager)).get("items").size())
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM invitations WHERE id = ?::uuid AND revoked_at IS NULL", Long::class.java, invitationId))

        val pending = api.user(home, Role.DOCTOR, UserStatus.PENDING)
        assertEquals(404, api.post("/api/v1/approvals/${pending.id}/approve", token = awayManager).response.status)
        assertEquals(404, api.post("/api/v1/approvals/${pending.id}/decline", mapOf("reason" to "no"), awayManager).response.status)
        assertEquals(0, api.body(api.get("/api/v1/approvals", awayManager)).get("items").size())

        val doctor = api.user(home, Role.DOCTOR)
        val assistant = api.user(home, Role.ASSISTANT)
        assertEquals(404, api.put("/api/v1/users/${doctor.id}/permissions/EQUIPMENT_MANAGE", token = awayManager).response.status)
        assertEquals(404, api.get("/api/v1/users/${doctor.id}/permissions", awayManager).response.status)
        assertEquals(404, api.delete("/api/v1/users/${doctor.id}/permissions/EQUIPMENT_MANAGE", awayManager).response.status)
        assertEquals(200, api.get("/api/v1/users/${doctor.id}/permissions", homeManager).response.status)

        assertEquals(404, api.put("/api/v1/doctors/${doctor.id}/assistant", mapOf("assistantId" to assistant.id.toString()), awayManager).response.status)
        assertEquals(200, api.put("/api/v1/doctors/${doctor.id}/assistant", mapOf("assistantId" to assistant.id.toString()), homeManager).response.status)
        assertEquals(404, api.delete("/api/v1/assistants/${assistant.id}/link", awayManager).response.status)

        // an invitation from the other branch cannot name this branch's doctor either
        val awayEmail = "y-${java.util.UUID.randomUUID()}@example.com"
        assertEquals(404, api.post("/api/v1/invitations", mapOf("email" to awayEmail, "role" to "ASSISTANT", "assignedDoctorId" to doctor.id.toString()), awayManager).response.status)
    }

    @Test
    fun `revoking an expired invitation works and is idempotent`() {
        val branch = api.newBranch()
        val manager = api.login(api.user(branch, Role.MANAGER).email)
        val inv = api.body(api.post("/api/v1/invitations", mapOf("email" to "e-${java.util.UUID.randomUUID()}@example.com", "role" to "DOCTOR"), manager)).get("invitation").get("id").asString()
        jdbc.update("UPDATE invitations SET expires_at = now() - interval '1 hour' WHERE id = ?::uuid", inv)
        assertEquals(200, api.delete("/api/v1/invitations/$inv", manager).response.status)
        assertEquals(200, api.delete("/api/v1/invitations/$inv", manager).response.status)
    }
}
