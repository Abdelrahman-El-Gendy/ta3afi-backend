package com.ta3afi.complaints

import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.Clinic
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID

class ComplaintFlowTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures

    private fun Clinic.completed(): UUID = appointment(price = 0).also { jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE id = ?", it) }

    private fun Clinic.feedback(appointment: UUID, token: String = patientToken, complaint: String? = "The room was cold") =
        api.post("/api/v1/appointments/$appointment/feedback", mapOf("rating" to 4, "comment" to "my name is Sara", "complaint" to complaint), token)

    private fun Clinic.complaintId(appointment: UUID): String = jdbc.queryForObject("SELECT id::text FROM complaints WHERE appointment_id = ?", String::class.java, appointment)!!

    @Test
    fun `one rating per own completed appointment`() {
        val c = Clinic(fx)
        val open = c.appointment(price = 0)
        assertEquals("appointment-not-completed", c.api.code(c.feedback(open)))
        val done = c.completed()
        val stranger = c.api.user(c.branch, Role.PATIENT)
        assertEquals(404, c.feedback(done, c.token(stranger)).response.status)
        assertEquals(201, c.feedback(done).response.status)
        assertEquals("already-rated", c.api.code(c.feedback(done)))
        assertEquals(400, c.api.post("/api/v1/appointments/${c.completed()}/feedback", mapOf("rating" to 6), c.patientToken).response.status)
    }

    @Test
    fun `the doctor reads the complaint text only, with nothing that identifies the patient`() {
        val c = Clinic(fx)
        val a = c.completed()
        c.feedback(a)
        val id = c.complaintId(a)
        for (path in listOf("/api/v1/complaints", "/api/v1/complaints/$id")) {
            val body = c.api.get(path, c.doctorToken).response.contentAsString
            assertEquals(true, body.contains("The room was cold"), body)
            for (secret in listOf(c.patient.id.toString(), a.toString(), c.patient.email, "patient", "appointment", "Sara", "notes")) {
                assertFalse(body.contains(secret, ignoreCase = true), "$path leaked $secret: $body")
            }
            // dates only: a time of day would point at the session
            assertFalse(body.contains(Regex("T\\d\\d:\\d\\d")), body)
        }
        val manager = c.api.get("/api/v1/complaints/$id", c.managerToken).response.contentAsString
        assertEquals(true, manager.contains(c.patient.id.toString()))
    }

    @Test
    fun `complaints are closed to other roles, other doctors and other branches`() {
        val c = Clinic(fx)
        val a = c.completed()
        c.feedback(a)
        val id = c.complaintId(a)
        assertEquals(403, c.api.get("/api/v1/complaints", c.patientToken).response.status)
        assertEquals(403, c.api.get("/api/v1/complaints/$id", c.token(fx.assistantFor(c.doctor, c.branch, c.manager))).response.status)
        assertEquals(404, c.api.get("/api/v1/complaints/$id", c.token(fx.doctor(c.branch))).response.status)
        assertEquals(404, c.api.get("/api/v1/complaints/$id", c.token(c.api.user(c.api.newBranch(), Role.MANAGER))).response.status)
        assertEquals(403, c.api.put("/api/v1/complaints/$id/status", mapOf("status" to "RESOLVED", "resolutionNote" to "x"), c.doctorToken).response.status)
    }

    @Test
    fun `the manager moves a complaint to resolved with a note, and the work is logged`() {
        val c = Clinic(fx)
        val a = c.completed()
        c.feedback(a)
        val id = c.complaintId(a)
        val path = "/api/v1/complaints/$id/status"
        assertEquals(1, c.notifications(c.manager, "COMPLAINT_NEW"))
        assertEquals(200, c.api.put(path, mapOf("status" to "UNDER_REVIEW"), c.managerToken).response.status)
        assertEquals("resolution-note-required", c.api.code(c.api.put(path, mapOf("status" to "RESOLVED"), c.managerToken)))
        assertEquals(201, c.api.post("/api/v1/complaints/$id/notes", mapOf("note" to "called"), c.managerToken).response.status)
        assertEquals(200, c.api.put(path, mapOf("status" to "RESOLVED", "resolutionNote" to "heater fixed"), c.managerToken).response.status)
        assertEquals("complaint-resolved", c.api.code(c.api.put(path, mapOf("status" to "UNDER_REVIEW"), c.managerToken)))
        assertEquals(2, c.jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'COMPLAINT_STATUS_CHANGED' AND entity_id = ?", Int::class.java, id))
    }

    @Test
    fun `the dashboard and report count today's work and money for the manager only`() {
        val c = Clinic(fx)
        val a = c.completed()
        c.jdbc.update("UPDATE appointments SET price = 200 WHERE id = ?", a)
        c.api.post("/api/v1/appointments/$a/payments/cash", mapOf("amount" to 200), c.managerToken)
        c.feedback(a)
        val dashboard = c.api.body(c.api.get("/api/v1/dashboard", c.managerToken))
        assertEquals(1, dashboard.get("openComplaints").asInt())
        assertEquals(200, dashboard.get("revenueToday").asInt())
        val today = java.time.LocalDate.now(java.time.ZoneId.of(c.jdbc.queryForObject("SELECT timezone FROM branches WHERE id = ?", String::class.java, c.branch.id)!!))
        val report = c.api.body(c.api.get("/api/v1/reports?from=$today&to=$today", c.managerToken))
        assertEquals(200, report.get("revenueByMethod").get("CASH").asInt())
        assertEquals("invalid-range", c.api.code(c.api.get("/api/v1/reports?from=2030-01-01&to=2032-01-01", c.managerToken)))
        for (token in listOf(c.doctorToken, c.patientToken)) assertEquals(403, c.api.get("/api/v1/dashboard", token).response.status)
    }
}
