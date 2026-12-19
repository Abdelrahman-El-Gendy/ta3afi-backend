package com.ta3afi.booking

import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID

/**
 * Role-based security tests (core rules, section 3) for every Phase 3 endpoint. Real accounts of each role log in.
 * "Denied" must be 403 (401 without a token); "allowed" must reach the business layer, which answers 200, 201, 204,
 * 400, 404 or 409 for these made-up ids, never 401, 403 or 5xx.
 */
class Phase3SecurityMatrixTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures

    private val id = UUID.randomUUID().toString()
    private val all = setOf("MANAGER", "DOCTOR", "ASSISTANT", "PATIENT")
    private val staff = setOf("MANAGER", "DOCTOR", "ASSISTANT")
    private val business = setOf(200, 201, 204, 400, 404, 409)

    private data class Endpoint(val method: String, val path: String, val allowed: Set<String>, val body: Any? = null)

    private val slotBody = mapOf("slotId" to UUID.randomUUID())

    private fun endpoints(equipmentName: String) = listOf(
        // scheduling
        Endpoint("POST", "/api/v1/doctors/$id/schedules", setOf("MANAGER", "DOCTOR"), mapOf("weekday" to 1, "startTime" to "10:00", "endTime" to "12:00", "slotMinutes" to 30)),
        Endpoint("GET", "/api/v1/doctors/$id/schedules", staff),
        Endpoint("DELETE", "/api/v1/schedules/$id", setOf("MANAGER", "DOCTOR")),
        Endpoint("GET", "/api/v1/doctors/$id/slots", all),
        Endpoint("POST", "/api/v1/doctors/$id/slots/generate?from=2030-01-01&to=2030-01-02", setOf("MANAGER")),
        Endpoint("POST", "/api/v1/slots/$id/close", setOf("MANAGER")),
        Endpoint("POST", "/api/v1/slots/$id/reopen", setOf("MANAGER")),
        Endpoint("POST", "/api/v1/holidays", setOf("MANAGER"), mapOf("date" to "2031-05-05", "name" to "Matrix day")),
        Endpoint("GET", "/api/v1/holidays", all),
        Endpoint("DELETE", "/api/v1/holidays/$id", setOf("MANAGER")),
        // equipment
        Endpoint("POST", "/api/v1/equipment", setOf("MANAGER"), mapOf("name" to equipmentName, "totalCount" to 1)),
        Endpoint("PUT", "/api/v1/equipment/$id", setOf("MANAGER"), mapOf("name" to "x", "totalCount" to 1)),
        Endpoint("DELETE", "/api/v1/equipment/$id", setOf("MANAGER")),
        Endpoint("GET", "/api/v1/equipment", staff),
        // booking
        Endpoint("GET", "/api/v1/doctors", all),
        Endpoint("POST", "/api/v1/booking/suggestions", setOf("PATIENT", "MANAGER"), mapOf("condition" to "back pain")),
        Endpoint("POST", "/api/v1/appointments", setOf("PATIENT"), slotBody),
        Endpoint("POST", "/api/v1/appointments/manager-booking", setOf("MANAGER"), mapOf("patientId" to UUID.randomUUID(), "slotId" to UUID.randomUUID())),
        Endpoint("GET", "/api/v1/appointments", all),
        Endpoint("GET", "/api/v1/appointments/$id", all),
        Endpoint("POST", "/api/v1/appointments/$id/confirm", setOf("PATIENT")),
        Endpoint("POST", "/api/v1/appointments/$id/cancel", setOf("PATIENT", "MANAGER")),
        Endpoint("PUT", "/api/v1/appointments/$id/assignment", setOf("MANAGER"), slotBody),
        Endpoint("POST", "/api/v1/qr/arrival", setOf("MANAGER", "ASSISTANT"), mapOf("token" to "nonsense")),
        Endpoint("POST", "/api/v1/waiting-list", setOf("PATIENT"), mapOf("doctorId" to UUID.randomUUID())),
        Endpoint("GET", "/api/v1/waiting-list", setOf("PATIENT", "MANAGER")),
        Endpoint("DELETE", "/api/v1/waiting-list/$id", setOf("PATIENT")),
        Endpoint("POST", "/api/v1/waiting-list/$id/accept", setOf("PATIENT")),
        Endpoint("POST", "/api/v1/waiting-list/$id/decline", setOf("PATIENT")),
        // sessions and medical data
        Endpoint("POST", "/api/v1/appointments/$id/session", setOf("DOCTOR")),
        Endpoint("GET", "/api/v1/sessions/$id", setOf("DOCTOR", "MANAGER")),
        Endpoint("PUT", "/api/v1/sessions/$id/notes", setOf("DOCTOR"), mapOf("clinicalNotes" to "x")),
        Endpoint("POST", "/api/v1/sessions/$id/complete", setOf("DOCTOR")),
        Endpoint("GET", "/api/v1/patients/$id/history", setOf("DOCTOR")),
        Endpoint("POST", "/api/v1/patients/$id/metrics", setOf("DOCTOR"), mapOf("type" to "PAIN_LEVEL", "value" to 3)),
        Endpoint("GET", "/api/v1/patients/$id/metrics", setOf("DOCTOR")),
        Endpoint("GET", "/api/v1/me/metrics", setOf("PATIENT")),
        Endpoint("PUT", "/api/v1/patients/me/health-profile", setOf("PATIENT"), mapOf("allergies" to "none")),
        Endpoint("GET", "/api/v1/patients/me/health-profile", setOf("PATIENT")),
        Endpoint("GET", "/api/v1/patients/$id/health-profile", setOf("DOCTOR")),
        Endpoint("POST", "/api/v1/plans", setOf("DOCTOR"), mapOf("patientId" to UUID.randomUUID(), "title" to "Plan")),
        Endpoint("GET", "/api/v1/plans", setOf("DOCTOR", "PATIENT", "MANAGER")),
        Endpoint("GET", "/api/v1/plans/$id", setOf("DOCTOR", "PATIENT", "MANAGER")),
        Endpoint("PATCH", "/api/v1/plans/$id", setOf("DOCTOR"), mapOf("title" to "New")),
        Endpoint("POST", "/api/v1/plans/$id/steps", setOf("DOCTOR"), mapOf("stepType" to "EXERCISE", "title" to "Step")),
        Endpoint("DELETE", "/api/v1/plans/$id/steps/$id", setOf("DOCTOR")),
        Endpoint("GET", "/api/v1/plans/$id/adherence", setOf("DOCTOR", "PATIENT")),
        Endpoint("POST", "/api/v1/plan-steps/$id/completions", setOf("PATIENT"), mapOf("clientUuid" to UUID.randomUUID())),
        Endpoint("POST", "/api/v1/referrals", setOf("DOCTOR"), mapOf("patientId" to UUID.randomUUID(), "toSpecialtyId" to 1, "reason" to "r")),
        Endpoint("GET", "/api/v1/referrals", setOf("DOCTOR", "MANAGER")),
        Endpoint("POST", "/api/v1/referrals/$id/approve", setOf("MANAGER")),
        Endpoint("POST", "/api/v1/referrals/$id/reject", setOf("MANAGER"), mapOf("decisionNote" to "no")),
        Endpoint("GET", "/api/v1/doctors/me/stats", setOf("DOCTOR")),
        Endpoint("GET", "/api/v1/doctors/$id/stats", setOf("MANAGER")),
    )

    @Test
    fun `no token means 401 on every Phase 3 endpoint`() {
        for (e in endpoints("n")) {
            assertEquals(401, fx.api.call(e.method, e.path, e.body).response.status, "${e.method} ${e.path}")
        }
    }

    @Test
    fun `every role gets exactly the access it should on every Phase 3 endpoint`() {
        val branch = fx.api.newBranch()
        for (role in listOf("PATIENT", "ASSISTANT", "DOCTOR", "MANAGER")) {
            val token = fx.api.login(fx.api.user(branch, Role.valueOf(role)).email)
            for (e in endpoints("Matrix device $role")) {
                val status = fx.api.call(e.method, e.path, e.body, token).response.status
                if (role in e.allowed) {
                    assertTrue(status in business, "$role should reach ${e.method} ${e.path} but got $status")
                } else {
                    assertEquals(403, status, "$role must be denied ${e.method} ${e.path}")
                }
            }
        }
    }

    @Test
    fun `grantable permissions open exactly their endpoints and nothing more`() {
        val branch = fx.api.newBranch()
        val manager = fx.api.user(branch, Role.MANAGER)
        val doctor = fx.api.user(branch, Role.DOCTOR)
        val assistant = fx.api.user(branch, Role.ASSISTANT)
        val manage = Endpoint("POST", "/api/v1/equipment", setOf(), mapOf("name" to "Perm device ${UUID.randomUUID()}", "totalCount" to 1))
        val assign = Endpoint("PUT", "/api/v1/appointments/$id/assignment", setOf(), slotBody)
        val checkin = Endpoint("POST", "/api/v1/qr/arrival", setOf(), mapOf("token" to "nonsense"))
        val managerOnly = Endpoint("POST", "/api/v1/holidays", setOf(), mapOf("date" to "2032-02-02", "name" to "x"))

        for (user in listOf(doctor, assistant)) {
            val t = fx.api.login(user.email)
            for (e in listOf(manage, assign, managerOnly)) assertEquals(403, fx.api.call(e.method, e.path, e.body, t).response.status, "${user.role} before grant: ${e.path}")
        }
        fx.grant(doctor, "PATIENT_CHECKIN", manager)
        fx.grant(doctor, "APPOINTMENT_ASSIGN", manager)
        fx.grant(assistant, "EQUIPMENT_MANAGE", manager)
        val dt = fx.api.login(doctor.email)
        val at = fx.api.login(assistant.email)
        assertEquals(404, fx.api.call(checkin.method, checkin.path, checkin.body, dt).response.status, "PATIENT_CHECKIN lets a doctor scan")
        assertEquals(404, fx.api.call(assign.method, assign.path, assign.body, dt).response.status, "APPOINTMENT_ASSIGN lets a doctor assign")
        assertEquals(201, fx.api.call(manage.method, manage.path, manage.body, at).response.status, "EQUIPMENT_MANAGE lets an assistant add devices")
        // a grant opens only its own endpoint
        assertEquals(403, fx.api.call(manage.method, manage.path, manage.body, dt).response.status)
        assertEquals(403, fx.api.call(assign.method, assign.path, assign.body, at).response.status)
        assertEquals(403, fx.api.call(managerOnly.method, managerOnly.path, managerOnly.body, dt).response.status)
        // revoking is effective at once
        fx.jdbc.update("UPDATE user_permissions SET revoked_at = now() WHERE user_id = ?", assistant.id)
        assertEquals(403, fx.api.call(manage.method, manage.path, manage.body, at).response.status)
    }
}
