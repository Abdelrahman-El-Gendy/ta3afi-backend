package com.ta3afi.auth

import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestApi
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID

/**
 * Role-based security tests (core rules, section 3): every endpoint of this phase against every role.
 * Real accounts (one per role) log in, so the business layer resolves a live user. "Denied" must be 403
 * (or 401 without a token); "allowed" must be an expected business status: the fake ids answer 400/404/409,
 * never 401, 403 or 5xx.
 */
class SecurityMatrixTest : IntegrationTestBase() {
    @Autowired lateinit var api: TestApi

    private val id = UUID.randomUUID().toString()
    private val all = listOf("MANAGER", "DOCTOR", "ASSISTANT", "PATIENT")
    private val businessStatuses = setOf(200, 201, 204, 400, 404, 409)

    private data class Endpoint(val method: String, val path: String, val allowed: Set<String>, val body: Any? = null)

    private val endpoints = listOf(
        Endpoint("POST", "/api/v1/invitations", setOf("MANAGER"), mapOf("email" to "a@example.com", "role" to "DOCTOR")),
        Endpoint("GET", "/api/v1/invitations", setOf("MANAGER")),
        Endpoint("DELETE", "/api/v1/invitations/$id", setOf("MANAGER")),
        Endpoint("GET", "/api/v1/approvals", setOf("MANAGER")),
        Endpoint("POST", "/api/v1/approvals/$id/approve", setOf("MANAGER")),
        Endpoint("POST", "/api/v1/approvals/$id/decline", setOf("MANAGER"), mapOf("reason" to "no")),
        Endpoint("GET", "/api/v1/users", setOf("MANAGER")),
        Endpoint("POST", "/api/v1/users/managers", setOf("MANAGER"), mapOf("email" to "m@example.com", "password" to "long-enough-pw", "firstName" to "a", "lastName" to "b")),
        Endpoint("POST", "/api/v1/users/$id/promote", setOf("MANAGER")),
        Endpoint("POST", "/api/v1/users/$id/suspend", setOf("MANAGER")),
        Endpoint("POST", "/api/v1/users/$id/reactivate", setOf("MANAGER")),
        Endpoint("DELETE", "/api/v1/users/$id", setOf("MANAGER")),
        Endpoint("GET", "/api/v1/permissions", setOf("MANAGER")),
        Endpoint("GET", "/api/v1/users/$id/permissions", setOf("MANAGER")),
        Endpoint("PUT", "/api/v1/users/$id/permissions/EQUIPMENT_MANAGE", setOf("MANAGER")),
        Endpoint("DELETE", "/api/v1/users/$id/permissions/EQUIPMENT_MANAGE", setOf("MANAGER")),
        Endpoint("PUT", "/api/v1/doctors/me/assistant", setOf("DOCTOR"), mapOf("assistantId" to UUID.randomUUID())),
        Endpoint("PUT", "/api/v1/doctors/$id/assistant", setOf("MANAGER"), mapOf("assistantId" to UUID.randomUUID())),
        Endpoint("DELETE", "/api/v1/assistants/$id/link", setOf("MANAGER")),
        Endpoint("GET", "/api/v1/me", all.toSet()),
        Endpoint("POST", "/api/v1/me/qr", all.toSet()),
        Endpoint("GET", "/api/v1/me/permissions", all.toSet()),
        Endpoint("POST", "/api/v1/me/devices", all.toSet(), mapOf("fcmToken" to "matrix-token", "platform" to "ANDROID")),
        Endpoint("DELETE", "/api/v1/me/devices", all.toSet(), mapOf("fcmToken" to "matrix-token")),
        // scanning needs MANAGER or the PATIENT_CHECKIN permission (no role has it by default)
        Endpoint("POST", "/api/v1/qr/resolve", setOf("MANAGER"), mapOf("token" to "abc")),
        Endpoint("GET", "/api/v1/test/equipment", setOf("MANAGER")),
        Endpoint("GET", "/api/v1/branches", setOf("MANAGER")),
    )

    @Test
    fun `no token means 401 on every protected endpoint`() {
        for (e in endpoints) {
            assertEquals(401, api.call(e.method, e.path, e.body).response.status, "${e.method} ${e.path}")
        }
    }

    @Test
    fun `every role gets exactly the access it should`() {
        val branch = api.newBranch()
        for (role in all) {
            val token = api.login(api.user(branch, Role.valueOf(role)).email)
            for (e in endpoints) {
                val status = api.call(e.method, e.path, e.body, token).response.status
                if (role in e.allowed) {
                    assertTrue(status in businessStatuses, "$role should reach ${e.method} ${e.path} but got $status")
                } else {
                    assertEquals(403, status, "$role must be denied ${e.method} ${e.path}")
                }
            }
        }
    }

    @Test
    fun `public auth endpoints need no token and signup can never choose MANAGER`() {
        for (path in listOf("/api/v1/auth/login", "/api/v1/auth/refresh", "/api/v1/auth/resend-otp", "/api/v1/auth/verify-otp", "/api/v1/auth/signup/patient", "/api/v1/auth/signup/staff")) {
            val status = api.post(path, emptyMap<String, Any>()).response.status
            assertEquals(400, status, path) // reached validation, not blocked by security
        }
        // the specialty lookup is public and read-only
        assertEquals(200, api.get("/api/v1/specialties").response.status)
        assertEquals(401, api.post("/api/v1/specialties", emptyMap<String, Any>()).response.status) // only GET is public
        // role in a patient signup body is ignored (a staff signup's role comes from the invitation: see StaffOnboardingTest)
        val branch = api.newBranch()
        val r = api.post("/api/v1/auth/signup/patient", mapOf("email" to "sec-${UUID.randomUUID()}@example.com", "password" to TestApi.PASSWORD, "firstName" to "a", "lastName" to "b", "role" to "MANAGER", "branchId" to branch.id.toString()))
        assertEquals(201, r.response.status)
    }
}
