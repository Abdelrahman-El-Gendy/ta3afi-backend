package com.ta3afi.attendance

import com.ta3afi.booking.BranchClock
import com.ta3afi.common.config.ServerTime
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.common.persistence.date
import com.ta3afi.common.persistence.db
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.time
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.settings.BranchSettings
import com.ta3afi.settings.SettingsService
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.User
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** The coordinates are used once to decide "inside the zone" and are never stored or logged. */
data class AttendanceRequest(
    @field:NotNull @field:Pattern(regexp = "GEOFENCE|MANUAL_BUTTON") val method: String?,
    @field:DecimalMin("-90") @field:DecimalMax("90") val latitude: Double? = null,
    @field:DecimalMin("-180") @field:DecimalMax("180") val longitude: Double? = null,
)

/** All a doctor's app needs to watch the zone; every value is null or unused until a manager sets one. */
data class ZoneResponse(val latitude: BigDecimal?, val longitude: BigDecimal?, val radiusM: Int)

data class ConsentRequest(@field:NotBlank @field:Size(max = 40) val policyVersion: String)

data class AttendanceResponse(
    val id: UUID, val userId: UUID, val firstName: String, val lastName: String, val workDate: LocalDate,
    val shiftStart: LocalTime, val shiftEnd: LocalTime, val checkInAt: Instant?, val checkOutAt: Instant?,
    val status: String, val lateMinutes: Int, val checkInMethod: String?, val checkInWithinZone: Boolean?,
    val checkOutMethod: String?, val checkOutWithinZone: Boolean?,
)

private data class Shift(val userId: UUID, val start: LocalTime, val end: LocalTime)

@Service
class AttendanceService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val settings: SettingsService,
    private val clock: BranchClock,
    private val time: ServerTime,
    private val inbox: NotificationInbox,
) {
    // ---------------------------------------------------------------- consent

    @Transactional
    fun consent(req: ConsentRequest) {
        val me = current.user()
        revokeConsent()
        jdbc.sql("INSERT INTO location_consents (user_id, policy_version) VALUES (:u, :v)").param("u", me.id).param("v", req.policyVersion).update()
    }

    @Transactional
    fun revokeConsent() {
        jdbc.sql("UPDATE location_consents SET revoked_at = now() WHERE user_id = :u AND revoked_at IS NULL").param("u", current.user().id).update()
    }

    @Transactional(readOnly = true)
    fun zone(): ZoneResponse = settings.mine().let { ZoneResponse(it.geofenceLat, it.geofenceLng, it.geofenceRadiusM) }

    // ---------------------------------------------------------------- check in and out

    @Transactional
    fun checkIn(req: AttendanceRequest): AttendanceResponse {
        val me = current.user()
        val now = time.now()
        val zone = clock.zone(me.branchId)
        val date = now.atZone(zone).toLocalDate()
        val shift = shiftOf(me)
        val rules = settings.of(me.branchId)
        val inside = locate(me, req, rules, shift, now.atZone(zone).toLocalTime())
        if (inside == false) throw ConflictException("outside-zone")

        val onLeave = approvedLeave(me.id!!, date)
        val expected = onLeave == null && !holiday(me.branchId, date) && worksOn(me.id!!, date)
        if (expected && !now.isBefore(date.atTime(shift.end).atZone(zone).toInstant())) throw ConflictException("shift-ended")
        val late = if (expected) {
            val minutes = Duration.between(date.atTime(shift.start).atZone(zone).toInstant(), now).toMinutes() - rules.gracePeriodMinutes
            minutes.coerceAtLeast(0).toInt()
        } else 0
        val status = if (late > 0) "LATE" else "PRESENT"

        // One row per user per day. The job may already have written it (PENDING, ABSENT, ON_LEAVE, HOLIDAY).
        val id = jdbc.sql(
            """INSERT INTO attendance_records (branch_id, user_id, work_date, shift_start, shift_end, check_in_at, check_in_method, check_in_within_zone, status, late_minutes, leave_request_id)
               VALUES (:b, :u, :d, :s, :e, :at, :m, :z, :st, :late, :leave)
               ON CONFLICT (user_id, work_date) DO UPDATE SET check_in_at = :at, check_in_method = :m, check_in_within_zone = :z, status = :st, late_minutes = :late
               WHERE attendance_records.check_in_at IS NULL RETURNING id""",
        ).param("b", me.branchId).param("u", me.id).param("d", date).param("s", shift.start).param("e", shift.end).param("at", now.db())
            .param("m", req.method).param("z", inside).param("st", status).param("late", late).param("leave", onLeave)
            .query(UUID::class.java).optional().orElseThrow { ConflictException("already-checked-in") }

        if (late > 0) propose(me, id, date, late, rules)
        return byId(id)
    }

    @Transactional
    fun checkOut(req: AttendanceRequest): AttendanceResponse {
        val me = current.user()
        val now = time.now()
        val local = now.atZone(clock.zone(me.branchId))
        val inside = locate(me, req, settings.of(me.branchId), shiftOf(me), local.toLocalTime())
        // Leaving the zone is exactly what a check-out may report, so being outside is recorded, not refused.
        val id = jdbc.sql(
            """UPDATE attendance_records SET check_out_at = :at, check_out_method = :m, check_out_within_zone = :z
               WHERE user_id = :u AND work_date = :d AND check_in_at IS NOT NULL AND check_out_at IS NULL RETURNING id""",
        ).param("at", now.db()).param("m", req.method).param("z", inside).param("u", me.id).param("d", local.toLocalDate())
            .query(UUID::class.java).optional().orElseThrow { ConflictException("not-checked-in") }
        return byId(id)
    }

    /** Automatic (geofence) reports need consent and are taken only around the shift. Returns null when no zone is configured. */
    private fun locate(me: User, req: AttendanceRequest, rules: BranchSettings, shift: Shift, now: LocalTime): Boolean? {
        if (req.method == "GEOFENCE") {
            val consented = jdbc.sql("SELECT EXISTS (SELECT 1 FROM location_consents WHERE user_id = :u AND revoked_at IS NULL)")
                .param("u", me.id).query(Boolean::class.javaObjectType).single()
            if (!consented) throw ConflictException("location-consent-required")
            val minute = now.toSecondOfDay() / 60
            if (minute < shift.start.toSecondOfDay() / 60 - 60 || minute > shift.end.toSecondOfDay() / 60 + 60) throw ConflictException("outside-shift")
        }
        val lat = rules.geofenceLat?.toDouble() ?: return null
        val lng = rules.geofenceLng?.toDouble() ?: return null
        if (req.latitude == null || req.longitude == null) throw BadRequestException("location-required")
        return metres(lat, lng, req.latitude, req.longitude) <= rules.geofenceRadiusM
    }

    private fun metres(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val a = sin(Math.toRadians(lat2 - lat1) / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(Math.toRadians(lng2 - lng1) / 2).pow(2)
        return 2 * 6_371_000 * asin(sqrt(a))
    }

    // ---------------------------------------------------------------- lateness

    /** The system only proposes the deduction and warns; a manager confirms or waives it. */
    private fun propose(user: User, attendanceId: UUID, date: LocalDate, late: Int, rules: BranchSettings) {
        val own = jdbc.sql(
            """SELECT late_rate_per_minute FROM staff_compensation WHERE user_id = :u AND late_rate_per_minute IS NOT NULL
               AND effective_from <= :d AND (effective_to IS NULL OR effective_to > :d)""",
        ).param("u", user.id).param("d", date).query(BigDecimal::class.java).optional().orElse(null)
        val rate = own ?: rules.defaultLateRatePerMinute
        val amount = rate.multiply(BigDecimal(late)).let { a -> rules.maxDailyDeduction?.let { a.min(it) } ?: a }
        jdbc.sql(
            """INSERT INTO lateness_penalties (branch_id, user_id, attendance_id, late_minutes, grace_minutes_applied, rate_applied, amount, warning_sent_at)
               VALUES (:b, :u, :a, :late, :grace, :rate, :amount, now()) ON CONFLICT (attendance_id) DO NOTHING""",
        ).param("b", user.branchId).param("u", user.id).param("a", attendanceId).param("late", late).param("grace", rules.gracePeriodMinutes)
            .param("rate", rate).param("amount", amount).update()
        inbox.notify(user.id!!, user.branchId, "LATE_WARNING", "late-warning", mapOf("minutes" to late.toString()))
    }

    // ---------------------------------------------------------------- the job

    /**
     * For today and yesterday, every doctor expected to work: leave and holidays are recorded as such; a doctor who has
     * not arrived once the grace period ends is warned (once, by the PENDING row); after the shift that row is ABSENT.
     */
    @Transactional
    fun sweep(): Int {
        var changed = 0
        val branches = jdbc.sql("SELECT id FROM branches").query(UUID::class.java).list().filterNotNull()
        for (branch in branches) {
            val zone = clock.zone(branch)
            val now = time.now()
            val today = now.atZone(zone).toLocalDate()
            val grace = settings.of(branch).gracePeriodMinutes.toLong()
            for (date in listOf(today.minusDays(1), today)) {
                val shifts = jdbc.sql(
                    """SELECT u.id, sp.shift_start, sp.shift_end FROM users u JOIN staff_profiles sp ON sp.user_id = u.id
                       WHERE u.branch_id = :b AND u.role = 'DOCTOR' AND u.status = 'VERIFIED' AND u.deleted_at IS NULL
                       AND sp.shift_start IS NOT NULL AND sp.shift_end IS NOT NULL AND sp.join_date <= :d AND ${worksSql("u.id")}""",
                ).param("b", branch).param("d", date).param("wd", date.dayOfWeek.value)
                    .query { rs, _ -> Shift(rs.uuid("id")!!, rs.time("shift_start")!!, rs.time("shift_end")!!) }.list()
                for (shift in shifts) {
                    val starts = date.atTime(shift.start).atZone(zone).toInstant()
                    val ends = date.atTime(shift.end).atZone(zone).toInstant()
                    val leave = approvedLeave(shift.userId, date)
                    changed += when {
                        leave != null -> mark(branch, shift, date, "ON_LEAVE", leave)
                        holiday(branch, date) -> mark(branch, shift, date, "HOLIDAY", null)
                        now.isAfter(starts.plus(Duration.ofMinutes(grace))) -> {
                            val new = mark(branch, shift, date, "PENDING", null)
                            if (new == 1 && now.isBefore(ends)) inbox.notify(shift.userId, branch, "MISSING_CHECK_IN", "missing-check-in")
                            val absent = if (now.isBefore(ends)) 0 else jdbc.sql(
                                "UPDATE attendance_records SET status = 'ABSENT' WHERE user_id = :u AND work_date = :d AND status = 'PENDING'",
                            ).param("u", shift.userId).param("d", date).update()
                            if (absent == 1) inbox.notifyManagers(branch, "STAFF_ABSENT", "staff-absent", mapOf("date" to date.toString()), mapOf("userId" to shift.userId.toString()))
                            new + absent
                        }
                        else -> 0
                    }
                }
                changed += clearLateOnLeave(branch, date)
            }
        }
        return changed
    }

    /**
     * A check-in that was still open while the leave was approved is left LATE. Same clean-up as the approval: the day
     * counts as attended, and a deduction the manager has not decided is waived.
     */
    private fun clearLateOnLeave(branch: UUID, date: LocalDate): Int {
        val late = """attendance_records r JOIN leave_requests l ON l.requester_id = r.user_id AND l.status = 'APPROVED'
            AND r.work_date BETWEEN l.start_date AND l.end_date"""
        jdbc.sql(
            """UPDATE lateness_penalties p SET status = 'WAIVED', decided_by = x.decided_by, decided_at = now(), decision_note = 'Approved leave'
               FROM (SELECT r.id, l.decided_by FROM $late WHERE r.branch_id = :b AND r.work_date = :d AND r.status = 'LATE') x
               WHERE p.attendance_id = x.id AND p.status = 'PROPOSED'""",
        ).param("b", branch).param("d", date).update()
        return jdbc.sql(
            """UPDATE attendance_records a SET status = 'PRESENT', late_minutes = 0, leave_request_id = x.leave_id
               FROM (SELECT r.id, l.id AS leave_id FROM $late WHERE r.branch_id = :b AND r.work_date = :d AND r.status = 'LATE') x
               WHERE a.id = x.id""",
        ).param("b", branch).param("d", date).update()
    }

    private fun mark(branch: UUID, shift: Shift, date: LocalDate, status: String, leave: UUID?): Int =
        jdbc.sql(
            """INSERT INTO attendance_records (branch_id, user_id, work_date, shift_start, shift_end, status, leave_request_id)
               VALUES (:b, :u, :d, :s, :e, :st, :l)
               ON CONFLICT (user_id, work_date) DO UPDATE SET status = :st, leave_request_id = :l
               -- A leave approved while an earlier run was still open did not see that run's row.
               WHERE :st = 'ON_LEAVE' AND attendance_records.status IN ('PENDING','ABSENT') AND attendance_records.check_in_at IS NULL""",
        ).param("b", branch).param("u", shift.userId).param("d", date).param("s", shift.start).param("e", shift.end).param("st", status).param("l", leave).update()

    // ---------------------------------------------------------------- reads

    @Transactional(readOnly = true)
    fun mine(pageable: Pageable): PageResponse<AttendanceResponse> {
        val me = current.user()
        return jdbc.page(COLS, "$FROM WHERE r.user_id = :u", mapOf("u" to me.id), "r.work_date DESC", pageable, mapper)
    }

    @Transactional(readOnly = true)
    fun branch(date: LocalDate?, pageable: Pageable): PageResponse<AttendanceResponse> {
        val me = current.user()
        return jdbc.page(COLS, "$FROM WHERE r.branch_id = :b AND r.work_date = :d", mapOf("b" to me.branchId, "d" to (date ?: today(me.branchId))), "u.first_name, r.id", pageable, mapper)
    }

    private fun today(branchId: UUID) = time.now().atZone(clock.zone(branchId)).toLocalDate()

    private fun byId(id: UUID) = jdbc.sql("SELECT $COLS FROM $FROM WHERE r.id = :id").param("id", id).query(mapper).single()

    private fun shiftOf(user: User): Shift =
        jdbc.sql("SELECT shift_start, shift_end FROM staff_profiles WHERE user_id = :u AND shift_start IS NOT NULL AND shift_end IS NOT NULL")
            .param("u", user.id).query { rs, _ -> Shift(user.id!!, rs.time("shift_start")!!, rs.time("shift_end")!!) }.optional()
            .orElseThrow { ConflictException("no-shift") }

    private fun worksSql(doctor: String) =
        "EXISTS (SELECT 1 FROM doctor_schedules ds WHERE ds.doctor_id = $doctor AND ds.deleted_at IS NULL AND ds.weekday = :wd AND ds.valid_from <= :d AND (ds.valid_to IS NULL OR ds.valid_to >= :d))"

    private fun worksOn(userId: UUID, date: LocalDate): Boolean =
        jdbc.sql("SELECT ${worksSql(":u")}").param("u", userId).param("wd", date.dayOfWeek.value).param("d", date).query(Boolean::class.javaObjectType).single()

    private fun approvedLeave(userId: UUID, date: LocalDate): UUID? =
        jdbc.sql("SELECT id FROM leave_requests WHERE requester_id = :u AND status = 'APPROVED' AND :d BETWEEN start_date AND end_date")
            .param("u", userId).param("d", date).query(UUID::class.java).optional().orElse(null)

    private fun holiday(branchId: UUID, date: LocalDate): Boolean =
        jdbc.sql("SELECT EXISTS (SELECT 1 FROM branch_holidays WHERE branch_id = :b AND deleted_at IS NULL AND holiday_date = :d)")
            .param("b", branchId).param("d", date).query(Boolean::class.javaObjectType).single()

    private val mapper = RowMapper<AttendanceResponse> { rs, _ ->
        AttendanceResponse(
            rs.uuid("id")!!, rs.uuid("user_id")!!, rs.getString("first_name"), rs.getString("last_name"), rs.date("work_date")!!,
            rs.time("shift_start")!!, rs.time("shift_end")!!, rs.instant("check_in_at"), rs.instant("check_out_at"),
            rs.getString("status"), rs.getInt("late_minutes"), rs.getString("check_in_method"), rs.getObject("check_in_within_zone") as Boolean?,
            rs.getString("check_out_method"), rs.getObject("check_out_within_zone") as Boolean?,
        )
    }

    private companion object {
        const val COLS = "r.id, r.user_id, u.first_name, u.last_name, r.work_date, r.shift_start, r.shift_end, r.check_in_at, r.check_out_at, r.status, r.late_minutes, r.check_in_method, r.check_in_within_zone, r.check_out_method, r.check_out_within_zone"
        const val FROM = "attendance_records r JOIN users u ON u.id = r.user_id"
    }
}
