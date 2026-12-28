package com.ta3afi.leave

import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.Clinic
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.LocalDate
import java.time.ZoneId

class LeaveFlowTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures

    private fun Clinic.request(token: String, from: LocalDate, to: LocalDate = from) =
        api.post("/api/v1/leave-requests", mapOf("startDate" to from, "endDate" to to, "reason" to "family"), token)

    private fun Clinic.id(r: org.springframework.test.web.servlet.MvcResult): String {
        assertEquals(201, r.response.status, r.response.contentAsString)
        return api.body(r).get("id").asString()
    }

    /** The branch-local date of a slot [hours] from now. */
    private fun Clinic.dayOfSlot(slot: java.util.UUID): LocalDate =
        jdbc.queryForObject("SELECT (s.starts_at AT TIME ZONE b.timezone)::date FROM slots s JOIN branches b ON b.id = s.branch_id WHERE s.id = ?", LocalDate::class.java, slot)!!

    @Test
    fun `approval closes the doctor's slots, queues booked patients and tells them and the manager`() {
        val c = Clinic(fx)
        val booked = fx.slot(c.doctor, 200)
        val appointment = fx.book(c.patientToken, booked)
        val day = c.dayOfSlot(booked)
        val id = c.id(c.request(c.doctorToken, day))
        assertEquals(200, c.api.post("/api/v1/leave-requests/$id/approve", null, c.managerToken).response.status)
        assertEquals("CLOSED", fx.slotStatus(booked))
        assertEquals("REASSIGN_NEEDED", fx.appointmentStatus(appointment))
        assertEquals(1, c.notifications(c.patient, "APPOINTMENT_REASSIGN_NEEDED"))
        assertEquals(1, c.notifications(c.manager, "LEAVE_CONFLICTS"))
        assertEquals(1, c.notifications(c.doctor, "LEAVE_APPROVED"))
    }

    @Test
    fun `a decline needs a reason, which reaches the requester, and a decision is final`() {
        val c = Clinic(fx)
        val id = c.id(c.request(c.doctorToken, LocalDate.now().plusDays(40)))
        assertEquals(400, c.api.post("/api/v1/leave-requests/$id/decline", mapOf("reason" to "  "), c.managerToken).response.status)
        assertEquals(200, c.api.post("/api/v1/leave-requests/$id/decline", mapOf("reason" to "busy week"), c.managerToken).response.status)
        assertEquals(1, c.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'LEAVE_DECLINED' AND params::text LIKE '%busy week%'", Int::class.java, c.doctor.id))
        assertEquals("leave-already-decided", c.api.code(c.api.post("/api/v1/leave-requests/$id/approve", null, c.managerToken)))
    }

    @Test
    fun `overlapping or past requests are refused, and only a pending one can be cancelled by its owner`() {
        val c = Clinic(fx)
        val day = LocalDate.now().plusDays(50)
        val id = c.id(c.request(c.doctorToken, day, day.plusDays(2)))
        assertEquals("leave-overlap", c.api.code(c.request(c.doctorToken, day.plusDays(1))))
        assertEquals("leave-in-past", c.api.code(c.request(c.doctorToken, LocalDate.now().minusDays(3))))
        assertEquals("invalid-range", c.api.code(c.request(c.doctorToken, day.plusDays(10), day.plusDays(9))))
        val colleague = fx.doctor(c.branch)
        assertEquals(404, c.api.post("/api/v1/leave-requests/$id/cancel", null, c.token(colleague)).response.status)
        assertEquals(200, c.api.post("/api/v1/leave-requests/$id/cancel", null, c.doctorToken).response.status)
    }

    @Test
    fun `a doctor sees the linked assistant's request but cannot decide it, and only the manager can`() {
        val c = Clinic(fx)
        val assistant = fx.assistantFor(c.doctor, c.branch, c.manager)
        val assistantToken = c.token(assistant)
        val id = c.id(c.request(assistantToken, LocalDate.now().plusDays(60)))
        fun total(token: String) = c.api.body(c.api.get("/api/v1/leave-requests", token)).get("totalElements").asInt()
        assertEquals(1, total(c.doctorToken))
        assertEquals(0, total(c.token(fx.doctor(c.branch))))
        assertEquals(1, total(c.managerToken))
        assertEquals(403, c.api.post("/api/v1/leave-requests/$id/approve", null, c.doctorToken).response.status)
        assertEquals(403, c.api.post("/api/v1/leave-requests/$id/approve", null, assistantToken).response.status)
        assertEquals(403, c.request(c.patientToken, LocalDate.now().plusDays(3)).response.status)
        val elsewhere = c.api.user(c.api.newBranch(), Role.MANAGER)
        assertEquals(404, c.api.post("/api/v1/leave-requests/$id/approve", null, c.token(elsewhere)).response.status)
    }

    @Test
    fun `slots generated after approval skip the leave days`() {
        val c = Clinic(fx)
        val zone = ZoneId.of(c.jdbc.queryForObject("SELECT timezone FROM branches WHERE id = ?", String::class.java, c.branch.id)!!)
        val day = LocalDate.now(zone).plusDays(10)
        c.jdbc.update("INSERT INTO doctor_schedules (branch_id, doctor_id, weekday, start_time, end_time, slot_minutes) VALUES (?, ?, ?, '09:00', '10:00', 30)", c.branch.id, c.doctor.id, day.dayOfWeek.value)
        val id = c.id(c.request(c.doctorToken, day))
        c.api.post("/api/v1/leave-requests/$id/approve", null, c.managerToken)
        val r = c.api.post("/api/v1/doctors/${c.doctor.id}/slots/generate?from=$day&to=$day", null, c.managerToken)
        assertEquals(0, c.api.body(r).get("created").asInt())
    }

    @Test
    fun `a leave request needs a reason`() {
        val c = Clinic(fx)
        val day = LocalDate.now().plusDays(70)
        assertEquals(400, c.api.post("/api/v1/leave-requests", mapOf("startDate" to day, "endDate" to day), c.doctorToken).response.status)
    }
}
