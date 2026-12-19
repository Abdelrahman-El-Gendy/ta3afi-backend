package com.ta3afi.support

import com.ta3afi.branch.Branch
import com.ta3afi.users.Role
import com.ta3afi.users.User
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Test data for the booking and session features: doctors with profiles, slots, links, appointments. */
@Component
class BookingFixtures(val api: TestApi, val jdbc: JdbcTemplate) {

    fun doctor(branch: Branch, specialty: String? = null): User {
        val d = api.user(branch, Role.DOCTOR)
        jdbc.update("INSERT INTO staff_profiles (user_id, seniority, shift_start, shift_end, join_date) VALUES (?, 'SENIOR', '09:00', '17:00', current_date)", d.id)
        if (specialty != null) {
            jdbc.update("INSERT INTO doctor_specialties (doctor_id, specialty_id, is_primary) SELECT ?, id, true FROM specialties WHERE code = ?", d.id, specialty)
        }
        return d
    }

    fun assistantFor(doctor: User, branch: Branch, manager: User): User {
        val a = api.user(branch, Role.ASSISTANT)
        jdbc.update("INSERT INTO doctor_assistants (doctor_id, assistant_id, assigned_by) VALUES (?, ?, ?)", doctor.id, a.id, manager.id)
        return a
    }

    fun grant(user: User, permission: String, by: User) {
        jdbc.update("INSERT INTO user_permissions (user_id, permission_id, granted_by) SELECT ?, id, ? FROM permissions WHERE code = ?", user.id, by.id, permission)
    }

    /** A slot [hours] from now. Different tests use different offsets so one doctor's slots never overlap. */
    fun slot(doctor: User, hoursFromNow: Long, minutes: Long = 30): UUID = slotAt(doctor, Instant.now().plus(Duration.ofHours(hoursFromNow)), minutes)

    fun slotAt(doctor: User, start: Instant, minutes: Long = 30): UUID =
        jdbc.queryForObject(
            "INSERT INTO slots (branch_id, doctor_id, starts_at, ends_at) VALUES (?, ?, ?, ?) RETURNING id", UUID::class.java,
            doctor.branchId, doctor.id, start.atOffset(ZoneOffset.UTC), start.plus(Duration.ofMinutes(minutes)).atOffset(ZoneOffset.UTC),
        )!!

    fun equipment(branch: Branch, name: String = "Device ${UUID.randomUUID()}", count: Int = 1, status: String = "AVAILABLE"): UUID =
        jdbc.queryForObject("INSERT INTO equipment (branch_id, name, total_count, status) VALUES (?, ?, ?, ?) RETURNING id", UUID::class.java, branch.id, name, count, status)!!

    /** Books through the real API and returns the appointment id. */
    fun book(patientToken: String, slotId: UUID, extra: Map<String, Any?> = emptyMap()): UUID {
        val r = api.post("/api/v1/appointments", mapOf("slotId" to slotId) + extra, patientToken)
        check(r.response.status == 201) { "booking failed: ${r.response.status} ${r.response.contentAsString}" }
        return UUID.fromString(api.body(r).get("id").asString())
    }

    fun appointmentStatus(id: UUID): String = jdbc.queryForObject("SELECT status FROM appointments WHERE id = ?", String::class.java, id)!!
    fun slotStatus(id: UUID): String = jdbc.queryForObject("SELECT status FROM slots WHERE id = ?", String::class.java, id)!!
    fun sensitiveReads(actor: UUID, resource: String): Int =
        jdbc.queryForObject("SELECT count(*) FROM sensitive_access_log WHERE actor_user_id = ? AND resource_type = ?", Int::class.java, actor, resource)!!
}
