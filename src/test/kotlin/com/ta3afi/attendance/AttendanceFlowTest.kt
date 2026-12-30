package com.ta3afi.attendance

import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.Clinic
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.MovableTime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.LocalDate
import java.time.ZoneId

class AttendanceFlowTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures
    @Autowired lateinit var time: MovableTime
    @Autowired lateinit var job: AttendanceService

    @AfterEach fun realTime() { time.at = null }

    private val monday: LocalDate = LocalDate.of(2031, 3, 3)

    /** A clinic whose doctor works Mondays 09:00 to 17:00. */
    private fun clinic(): Clinic = Clinic(fx).also {
        it.jdbc.update("INSERT INTO doctor_schedules (branch_id, doctor_id, weekday, start_time, end_time, slot_minutes) VALUES (?, ?, 1, '09:00', '17:00', 30)", it.branch.id, it.doctor.id)
    }

    private fun Clinic.at(clockTime: String, date: LocalDate = monday) {
        val zone = ZoneId.of(jdbc.queryForObject("SELECT timezone FROM branches WHERE id = ?", String::class.java, branch.id)!!)
        time.at = date.atTime(java.time.LocalTime.parse(clockTime)).atZone(zone).toInstant()
    }

    private fun Clinic.checkIn(extra: Map<String, Any?> = emptyMap()) = api.post("/api/v1/attendance/check-in", mapOf("method" to "MANUAL_BUTTON") + extra, doctorToken)
    private fun Clinic.record(column: String): String? =
        jdbc.queryForList("SELECT $column::text FROM attendance_records WHERE user_id = ? AND work_date = ?", String::class.java, doctor.id, monday).firstOrNull()
    private fun Clinic.penalties(): Int = jdbc.queryForObject("SELECT count(*) FROM lateness_penalties WHERE user_id = ?", Int::class.java, doctor.id)!!

    @Test
    fun `inside the grace period is on time`() {
        val c = clinic()
        c.at("09:05")
        assertEquals(201, c.checkIn().response.status)
        assertEquals("PRESENT", c.record("status"))
        assertEquals(0, c.penalties())
    }

    @Test
    fun `lateness is counted after the grace period with the doctor's own rate, and only proposed`() {
        val c = clinic()
        c.api.put("/api/v1/settings", mapOf("gracePeriodMinutes" to 10, "defaultLateRatePerMinute" to 1, "maxDailyDeduction" to 50), c.managerToken)
        assertEquals(201, c.api.post("/api/v1/staff/${c.doctor.id}/compensation", mapOf("lateRatePerMinute" to 3, "monthlySalary" to 20000, "effectiveFrom" to "2031-01-01"), c.managerToken).response.status)
        c.at("09:25")
        val r = c.checkIn()
        assertEquals("LATE", c.record("status"))
        assertEquals("15", c.record("late_minutes"))
        assertFalse(r.response.contentAsString.contains("amount") || r.response.contentAsString.contains("rate"))
        val row = c.jdbc.queryForMap("SELECT status, amount::int AS amount, warning_sent_at IS NOT NULL AS warned FROM lateness_penalties WHERE user_id = ?", c.doctor.id)
        assertEquals("PROPOSED", row["status"])
        assertEquals(45, row["amount"])
        assertEquals(true, row["warned"])
        assertEquals(1, c.notifications(c.doctor, "LATE_WARNING"))
    }

    @Test
    fun `only the manager sees amounts and decides, once`() {
        val c = clinic()
        c.at("10:00")
        c.checkIn()
        time.at = null
        val list = c.api.body(c.api.get("/api/v1/penalties?status=PROPOSED", c.managerToken))
        val id = list.get("items").get(0).get("id").asString()
        assertEquals(403, c.api.get("/api/v1/penalties", c.doctorToken).response.status)
        assertEquals(403, c.api.post("/api/v1/penalties/$id/confirm", null, c.doctorToken).response.status)
        assertEquals(403, c.api.get("/api/v1/staff/${c.doctor.id}/compensation", c.doctorToken).response.status)
        assertEquals(200, c.api.post("/api/v1/penalties/$id/confirm", mapOf("note" to "ok"), c.managerToken).response.status)
        assertEquals("penalty-already-decided", c.api.code(c.api.post("/api/v1/penalties/$id/waive", null, c.managerToken)))
        assertFalse(c.api.get("/api/v1/attendance/me", c.doctorToken).response.contentAsString.contains("amount"))
    }

    @Test
    fun `a second check-in is refused and check-out uses server time`() {
        val c = clinic()
        c.at("09:00")
        c.checkIn()
        assertEquals("already-checked-in", c.api.code(c.checkIn()))
        c.at("17:02")
        assertEquals(200, c.api.post("/api/v1/attendance/check-out", mapOf("method" to "MANUAL_BUTTON", "checkOutAt" to "2000-01-01T00:00:00Z"), c.doctorToken).response.status)
        assertEquals(true, c.record("check_out_at")!!.startsWith("2031-03-03"))
    }

    @Test
    fun `a geofence check-in needs consent and the server decides whether it is inside the zone`() {
        val c = clinic()
        c.api.put("/api/v1/settings", mapOf("geofenceLat" to 30.0, "geofenceLng" to 31.0, "geofenceRadiusM" to 100), c.managerToken)
        c.at("09:00")
        val inside = mapOf("method" to "GEOFENCE", "latitude" to 30.0001, "longitude" to 31.0)
        assertEquals("location-consent-required", c.api.code(c.checkIn(inside)))
        c.api.post("/api/v1/attendance/consent", mapOf("policyVersion" to "1"), c.doctorToken)
        assertEquals("outside-zone", c.api.code(c.checkIn(mapOf("method" to "GEOFENCE", "latitude" to 30.1, "longitude" to 31.0))))
        assertEquals("location-required", c.api.code(c.checkIn()))
        assertEquals(201, c.checkIn(inside).response.status)
        assertEquals("true", c.record("check_in_within_zone"))
        c.at("20:00")
        assertEquals("outside-shift", c.api.code(c.api.post("/api/v1/attendance/check-out", mapOf("method" to "GEOFENCE", "latitude" to 30.1, "longitude" to 31.0), c.doctorToken)))
    }

    @Test
    fun `the job warns once when a doctor has not arrived and marks absence after the shift`() {
        val c = clinic()
        c.at("08:30")
        job.sweep()
        assertEquals(null, c.record("status"))
        c.at("09:20")
        repeat(2) { job.sweep() }
        assertEquals("PENDING", c.record("status"))
        assertEquals(1, c.notifications(c.doctor, "MISSING_CHECK_IN"))
        c.at("17:30")
        job.sweep()
        assertEquals("ABSENT", c.record("status"))
    }

    @Test
    fun `approved leave is never absence or lateness`() {
        val c = clinic()
        c.jdbc.update(
            "INSERT INTO leave_requests (branch_id, requester_id, start_date, end_date, status, decided_by, decided_at) VALUES (?, ?, ?, ?, 'APPROVED', ?, now())",
            c.branch.id, c.doctor.id, monday, monday, c.manager.id,
        )
        c.at("17:30")
        job.sweep()
        assertEquals("ON_LEAVE", c.record("status"))
        assertEquals(0, c.notifications(c.doctor, "MISSING_CHECK_IN"))
        c.at("11:00")
        c.checkIn()
        assertEquals("0", c.record("late_minutes"))
        assertEquals(0, c.penalties())
    }

    @Test
    fun `checking in after the shift is refused and the absence stays`() {
        val c = clinic()
        c.at("17:30")
        job.sweep()
        assertEquals("shift-ended", c.api.code(c.checkIn()))
        assertEquals("ABSENT", c.record("status"))
    }

    @Test
    fun `leave approved after a late arrival removes the lateness and waives the proposal`() {
        val c = clinic()
        c.at("10:00")
        c.checkIn()
        assertEquals(1, c.penalties())
        val id = c.api.body(c.api.post("/api/v1/leave-requests", mapOf("startDate" to monday, "endDate" to monday, "reason" to "sick"), c.doctorToken)).get("id").asString()
        assertEquals(200, c.api.post("/api/v1/leave-requests/$id/approve", null, c.managerToken).response.status)
        assertEquals("PRESENT", c.record("status"))
        assertEquals("0", c.record("late_minutes"))
        assertEquals("WAIVED", c.jdbc.queryForObject("SELECT status FROM lateness_penalties WHERE user_id = ?", String::class.java, c.doctor.id))
    }

    @Test
    fun `the manager sees how and where the check-in was made`() {
        val c = clinic()
        c.at("09:00")
        c.checkIn()
        val row = c.api.body(c.api.get("/api/v1/attendance?date=$monday", c.managerToken)).get("items").get(0)
        assertEquals("MANUAL_BUTTON", row.get("checkInMethod")?.asString())
        assertEquals(true, row.has("checkInWithinZone"))
    }

    @Test
    fun `a holiday is neither absence nor lateness`() {
        val c = clinic()
        c.jdbc.update("INSERT INTO branch_holidays (branch_id, holiday_date, name) VALUES (?, ?, 'Feast')", c.branch.id, monday)
        c.at("11:00")
        job.sweep()
        assertEquals("HOLIDAY", c.record("status"))
        c.checkIn()
        assertEquals("0", c.record("late_minutes"))
        assertEquals(0, c.penalties())
    }

    @Test
    fun `the deduction is capped and the manager can waive it`() {
        val c = clinic()
        c.api.put("/api/v1/settings", mapOf("defaultLateRatePerMinute" to 10, "maxDailyDeduction" to 50), c.managerToken)
        c.at("10:00")
        c.checkIn()
        assertEquals(50, c.jdbc.queryForObject("SELECT amount::int FROM lateness_penalties WHERE user_id = ?", Int::class.java, c.doctor.id))
        val id = c.jdbc.queryForObject("SELECT id::text FROM lateness_penalties WHERE user_id = ?", String::class.java, c.doctor.id)
        assertEquals("WAIVED", c.api.body(c.api.post("/api/v1/penalties/$id/waive", null, c.managerToken)).get("status").asString())
    }

    @Test
    fun `the manager sees the zone result of both check-in and check-out`() {
        val c = clinic()
        c.api.put("/api/v1/settings", mapOf("geofenceLat" to 30.0, "geofenceLng" to 31.0, "geofenceRadiusM" to 100), c.managerToken)
        c.api.post("/api/v1/attendance/consent", mapOf("policyVersion" to "1"), c.doctorToken)
        val inside = mapOf("method" to "GEOFENCE", "latitude" to 30.0001, "longitude" to 31.0)
        c.at("09:00")
        assertEquals(201, c.checkIn(inside).response.status)
        c.at("17:00")
        assertEquals(200, c.api.post("/api/v1/attendance/check-out", inside, c.doctorToken).response.status)
        val row = c.api.body(c.api.get("/api/v1/attendance?date=$monday", c.managerToken)).get("items").get(0)
        assertEquals("GEOFENCE", row.get("checkInMethod")?.asString())
        assertEquals("GEOFENCE", row.get("checkOutMethod")?.asString())
        assertEquals("true", row.get("checkInWithinZone")?.asString())
        assertEquals("true", row.get("checkOutWithinZone")?.asString())
    }

    @Test
    fun `leave approved later leaves a confirmed deduction alone`() {
        val c = clinic()
        c.at("10:00")
        c.checkIn()
        val penalty = c.jdbc.queryForObject("SELECT id::text FROM lateness_penalties WHERE user_id = ?", String::class.java, c.doctor.id)
        assertEquals(200, c.api.post("/api/v1/penalties/$penalty/confirm", null, c.managerToken).response.status)
        val id = c.api.body(c.api.post("/api/v1/leave-requests", mapOf("startDate" to monday, "endDate" to monday, "reason" to "sick"), c.doctorToken)).get("id").asString()
        assertEquals(200, c.api.post("/api/v1/leave-requests/$id/approve", null, c.managerToken).response.status)
        assertEquals("CONFIRMED", c.jdbc.queryForObject("SELECT status FROM lateness_penalties WHERE user_id = ?", String::class.java, c.doctor.id))
    }

    /** Leave approved while the job's transaction was open does not see the job's row, so the next run has to correct it. */
    /** A check-in still open while the leave is approved: the approval cannot see its row, so the job has to. */
    @Test
    fun `the job clears lateness on a day that has approved leave`() {
        for (decided in listOf("PROPOSED" to "WAIVED", "CONFIRMED" to "CONFIRMED")) {
            val (before, after) = decided
            val c = clinic()
            c.at("10:00")
            c.checkIn()
            if (before == "CONFIRMED") c.jdbc.update("UPDATE lateness_penalties SET status = 'CONFIRMED', decided_by = ?, decided_at = now() WHERE user_id = ?", c.manager.id, c.doctor.id)
            c.jdbc.update(
                "INSERT INTO leave_requests (branch_id, requester_id, start_date, end_date, status, decided_by, decided_at) VALUES (?, ?, ?, ?, 'APPROVED', ?, now())",
                c.branch.id, c.doctor.id, monday, monday, c.manager.id,
            )
            job.sweep()
            job.sweep()
            assertEquals("PRESENT", c.record("status"), before)
            assertEquals("0", c.record("late_minutes"), before)
            assertEquals(true, c.record("leave_request_id") != null, before)
            assertEquals(after, c.jdbc.queryForObject("SELECT status FROM lateness_penalties WHERE user_id = ?", String::class.java, c.doctor.id))
        }
    }

    @Test
    fun `the job puts a missed or pending day on leave once the leave is approved`() {
        for (clockTime in listOf("09:20", "17:30")) {
            val c = clinic()
            c.at(clockTime)
            job.sweep()
            c.jdbc.update(
                "INSERT INTO leave_requests (branch_id, requester_id, start_date, end_date, status, decided_by, decided_at) VALUES (?, ?, ?, ?, 'APPROVED', ?, now())",
                c.branch.id, c.doctor.id, monday, monday, c.manager.id,
            )
            job.sweep()
            assertEquals("ON_LEAVE", c.record("status"), clockTime)
            assertEquals(true, c.record("leave_request_id") != null, clockTime)
        }
    }

    @Test
    fun `a doctor reads the branch zone and nothing else from the settings`() {
        val c = clinic()
        c.api.put("/api/v1/settings", mapOf("geofenceLat" to 30.0, "geofenceLng" to 31.0, "geofenceRadiusM" to 150), c.managerToken)
        val r = c.api.get("/api/v1/attendance/zone", c.doctorToken)
        assertEquals(200, r.response.status, r.response.contentAsString)
        val zone = c.api.body(r)
        assertEquals(30.0, zone.get("latitude").asDouble())
        assertEquals(31.0, zone.get("longitude").asDouble())
        assertEquals(150, zone.get("radiusM").asInt())
        assertFalse(r.response.contentAsString.contains("rate", ignoreCase = true) || r.response.contentAsString.contains("deposit"))
        assertEquals(403, c.api.get("/api/v1/settings", c.doctorToken).response.status)
    }
}
