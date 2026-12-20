package com.ta3afi.booking

import com.ta3afi.common.audit.Audited
import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.persistence.date
import com.ta3afi.common.persistence.db
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.time
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.UserStatus
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.UUID

data class ScheduleRequest(
    @field:Min(1) @field:Max(7) val weekday: Int,
    @field:NotNull val startTime: LocalTime?,
    @field:NotNull val endTime: LocalTime?,
    @field:Min(10) @field:Max(240) val slotMinutes: Int,
    val validFrom: LocalDate? = null,
    val validTo: LocalDate? = null,
)

data class ScheduleResponse(
    val id: UUID, val doctorId: UUID, val weekday: Int, val startTime: LocalTime, val endTime: LocalTime,
    val slotMinutes: Int, val validFrom: LocalDate, val validTo: LocalDate?,
)

data class SlotResponse(
    val id: UUID, val doctorId: UUID, val startsAt: Instant, val endsAt: Instant, val status: String, val closedReason: String?,
)

private val FOREVER: LocalDate = LocalDate.of(9999, 12, 31)

/** Weekly working pattern per doctor (`doctor_schedules`). Slots are generated from it. */
@Service
class ScheduleService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val slots: SlotService,
    private val clock: BranchClock,
) {
    private val mapper = RowMapper<ScheduleResponse> { rs, _ ->
        ScheduleResponse(
            rs.uuid("id")!!, rs.uuid("doctor_id")!!, rs.getInt("weekday"), rs.time("start_time")!!, rs.time("end_time")!!,
            rs.getInt("slot_minutes"), rs.date("valid_from")!!, rs.date("valid_to"),
        )
    }

    @Transactional
    @Audited(action = "SCHEDULE_CREATED", entityType = "DOCTOR_SCHEDULE", entityId = "#result.id")
    fun create(doctorId: UUID, req: ScheduleRequest): ScheduleResponse {
        val me = current.user()
        val doctor = current.inMyBranch(doctorId)
        if (doctor.role != Role.DOCTOR || doctor.status != UserStatus.VERIFIED) throw NotFoundException("doctor")
        if (me.role == Role.DOCTOR && me.id != doctorId) forbidden()
        val start = req.startTime!!
        val end = req.endTime!!
        if (!end.isAfter(start)) throw BadRequestException("invalid-schedule")
        if (java.time.Duration.between(start, end).toMinutes() < req.slotMinutes) throw BadRequestException("invalid-schedule")
        val from = req.validFrom ?: clock.today(doctor.branchId)
        if (req.validTo != null && req.validTo.isBefore(from)) throw BadRequestException("invalid-schedule")
        val overlaps = jdbc.sql(
            """SELECT EXISTS (SELECT 1 FROM doctor_schedules WHERE doctor_id = :d AND weekday = :w AND deleted_at IS NULL
               AND start_time < :end AND end_time > :start
               AND valid_from <= :to AND COALESCE(valid_to, DATE '9999-12-31') >= :from)""",
        ).param("d", doctorId).param("w", req.weekday).param("end", end).param("start", start)
            .param("to", req.validTo ?: FOREVER).param("from", from).query(Boolean::class.javaObjectType).single()
        if (overlaps) throw ConflictException("schedule-overlap")
        val id = jdbc.sql(
            """INSERT INTO doctor_schedules (branch_id, doctor_id, weekday, start_time, end_time, slot_minutes, valid_from, valid_to, created_by)
               VALUES (:b, :d, :w, :start, :end, :m, :from, :to, :by) RETURNING id""",
        ).param("b", doctor.branchId).param("d", doctorId).param("w", req.weekday).param("start", start).param("end", end)
            .param("m", req.slotMinutes).param("from", from).param("to", req.validTo).param("by", me.id)
            .query(UUID::class.java).single()
        val created = get(id)
        slots.reopenScheduleSlots(doctor.branchId, created)
        slots.generateAhead(doctorId)
        return created
    }

    @Transactional
    @Audited(action = "SCHEDULE_DELETED", entityType = "DOCTOR_SCHEDULE", entityId = "#p0")
    fun delete(id: UUID) {
        val me = current.user()
        val schedule = get(id)
        val doctor = current.inMyBranch(schedule.doctorId)
        if (me.role == Role.DOCTOR && me.id != schedule.doctorId) forbidden()
        jdbc.sql("UPDATE doctor_schedules SET deleted_at = now() WHERE id = :id").param("id", id).update()
        slots.closeScheduleSlots(doctor.branchId, schedule)
    }

    @Transactional(readOnly = true)
    fun list(doctorId: UUID, pageable: Pageable): PageResponse<ScheduleResponse> {
        current.inMyBranch(doctorId)
        return jdbc.page("*", "doctor_schedules WHERE doctor_id = :d AND deleted_at IS NULL", mapOf("d" to doctorId), "weekday, start_time", pageable, mapper)
    }

    private fun get(id: UUID): ScheduleResponse =
        jdbc.sql("SELECT * FROM doctor_schedules WHERE id = :id AND deleted_at IS NULL").param("id", id).query(mapper).optional()
            .orElseThrow { NotFoundException("schedule") }
            .also { current.inMyBranch(it.doctorId) }
}

/** Slot generation, listing and the closing of slots (holidays, schedule changes, manual). */
@Service
class SlotService(
    private val jdbc: JdbcClient,
    private val template: JdbcTemplate,
    private val props: AppProperties,
    private val current: CurrentUserService,
    private val clock: BranchClock,
    private val events: AppointmentEvents,
    private val notifier: BookingNotifier,
) {
    private val mapper = RowMapper<SlotResponse> { rs, _ ->
        SlotResponse(rs.uuid("id")!!, rs.uuid("doctor_id")!!, rs.instant("starts_at")!!, rs.instant("ends_at")!!, rs.getString("status"), rs.getString("closed_reason"))
    }

    /** Creates the concrete slots of every schedule of [doctorId] between [from] and [to]; safe to repeat. Returns how many were new. */
    @Transactional
    fun generate(doctorId: UUID, from: LocalDate, to: LocalDate): Int {
        val doctor = jdbc.sql(
            "SELECT u.branch_id FROM users u WHERE u.id = :id AND u.role = 'DOCTOR' AND u.status = 'VERIFIED' AND u.deleted_at IS NULL",
        ).param("id", doctorId).query(UUID::class.java).optional().orElse(null) ?: return 0
        val zone = clock.zone(doctor)
        val schedules = jdbc.sql("SELECT * FROM doctor_schedules WHERE doctor_id = :d AND deleted_at IS NULL").param("d", doctorId)
            .query { rs, _ ->
                ScheduleResponse(
                    rs.uuid("id")!!, doctorId, rs.getInt("weekday"), rs.time("start_time")!!, rs.time("end_time")!!,
                    rs.getInt("slot_minutes"), rs.date("valid_from")!!, rs.date("valid_to"),
                )
            }.list()
        if (schedules.isEmpty()) return 0
        val holidays = jdbc.sql("SELECT holiday_date FROM branch_holidays WHERE branch_id = :b AND deleted_at IS NULL AND holiday_date BETWEEN :f AND :t")
            .param("b", doctor).param("f", from).param("t", to).query { rs, _ -> rs.date("holiday_date")!! }.set()
        val leave = jdbc.sql(
            "SELECT start_date, end_date FROM leave_requests WHERE requester_id = :d AND status = 'APPROVED' AND end_date >= :f AND start_date <= :t",
        ).param("d", doctorId).param("f", from).param("t", to)
            .query { rs, _ -> rs.date("start_date")!!..rs.date("end_date")!! }.list()
        val now = Instant.now()
        val rows = mutableListOf<Array<Any>>()
        var day = from
        while (!day.isAfter(to)) {
            val skip = day in holidays || leave.any { day in it }
            if (!skip) {
                for (s in schedules) {
                    if (s.weekday != day.dayOfWeek.value || day.isBefore(s.validFrom) || (s.validTo != null && day.isAfter(s.validTo))) continue
                    var t = s.startTime
                    while (!t.plusMinutes(s.slotMinutes.toLong()).isAfter(s.endTime) && !t.plusMinutes(s.slotMinutes.toLong()).isBefore(t)) {
                        val starts = ZonedDateTime.of(day, t, zone).toInstant()
                        val ends = starts.plusSeconds(s.slotMinutes * 60L)
                        if (starts.isAfter(now)) rows += arrayOf(doctor, doctorId, starts.db(), ends.db())
                        t = t.plusMinutes(s.slotMinutes.toLong())
                    }
                }
            }
            day = day.plusDays(1)
        }
        if (rows.isEmpty()) return 0
        // ON CONFLICT DO NOTHING also covers the exclusion constraint `slots_no_overlap`.
        return template.batchUpdate(
            "INSERT INTO slots (branch_id, doctor_id, starts_at, ends_at) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING", rows,
        ).sum()
    }

    @Transactional
    fun generateAhead(doctorId: UUID): Int {
        val branch = jdbc.sql("SELECT branch_id FROM users WHERE id = :id").param("id", doctorId).query(UUID::class.java).optional().orElse(null) ?: return 0
        val today = clock.today(branch)
        return generate(doctorId, today, today.plusDays(props.booking.slotHorizonDays.toLong()))
    }

    /** Nightly job: keeps every doctor's slots generated [AppProperties.Booking.slotHorizonDays] ahead. */
    fun generateForAllDoctors(): Int {
        val doctors = jdbc.sql(
            """SELECT DISTINCT ds.doctor_id FROM doctor_schedules ds JOIN users u ON u.id = ds.doctor_id
               WHERE ds.deleted_at IS NULL AND u.deleted_at IS NULL AND u.status = 'VERIFIED' AND u.role = 'DOCTOR'""",
        ).query(UUID::class.java).list().filterNotNull()
        return doctors.sumOf { generateAhead(it) }
    }

    /**
     * Closes every future slot in the range. OPEN ones just close. A BOOKED one whose appointment has not started
     * is closed too and the appointment moves to REASSIGN_NEEDED so a manager reassigns it (design rule 6).
     * Appointments already arrived, in progress or completed are left alone, with their slot.
     */
    @Transactional
    fun closeRange(branchId: UUID, doctorId: UUID?, from: Instant, to: Instant, reason: String): Int {
        val sql = StringBuilder("SELECT id, doctor_id, starts_at, status FROM slots WHERE branch_id = :b AND starts_at >= :f AND starts_at < :t AND starts_at > now() AND status IN ('OPEN','BOOKED')")
        if (doctorId != null) sql.append(" AND doctor_id = :d")
        sql.append(" ORDER BY id FOR UPDATE")
        var q = jdbc.sql(sql.toString()).param("b", branchId).param("f", maxOf(from, Instant.now()).db()).param("t", to.db())
        if (doctorId != null) q = q.param("d", doctorId)
        val found = q.query { rs, _ -> Triple(rs.uuid("id")!!, rs.instant("starts_at")!!, rs.getString("status")) }.list()
        var closed = 0
        for ((slotId, startsAt, status) in found) {
            if (status == "BOOKED") {
                val appt = jdbc.sql("SELECT id, patient_id, status FROM appointments WHERE slot_id = :s AND status NOT IN ($NOT_LIVE) FOR UPDATE")
                    .param("s", slotId).query { rs, _ -> Triple(rs.uuid("id")!!, rs.uuid("patient_id")!!, rs.getString("status")) }.optional().orElse(null)
                if (appt != null) {
                    if (appt.third !in NOT_STARTED) continue
                    jdbc.sql("UPDATE appointments SET status = 'REASSIGN_NEEDED', version = version + 1 WHERE id = :id").param("id", appt.first).update()
                    events.record(appt.first, "SLOT_CLOSED", appt.third, "REASSIGN_NEEDED", com.ta3afi.common.security.CurrentUser.id(), mapOf("reason" to reason))
                    notifier.appointmentNeedsReassign(appt.second, branchId, startsAt)
                }
            }
            jdbc.sql("UPDATE slots SET status = 'CLOSED', closed_reason = :r WHERE id = :id").param("r", reason).param("id", slotId).update()
            closed++
        }
        return closed
    }

    /** Re-opens slots a deleted holiday had closed. Slots whose appointment moved to REASSIGN_NEEDED reopen too (that appointment keeps waiting for a manager). */
    @Transactional
    fun reopenRange(branchId: UUID, from: Instant, to: Instant, reason: String): Int =
        jdbc.sql(
            """UPDATE slots s SET status = 'OPEN', closed_reason = NULL
               WHERE s.branch_id = :b AND s.status = 'CLOSED' AND s.closed_reason = :r AND s.starts_at >= :f AND s.starts_at < :t AND s.starts_at > now()
               AND NOT EXISTS (SELECT 1 FROM leave_requests l WHERE l.requester_id = s.doctor_id AND l.status = 'APPROVED'
                               AND (s.starts_at AT TIME ZONE (SELECT timezone FROM branches WHERE id = s.branch_id))::date BETWEEN l.start_date AND l.end_date)""",
        ).param("b", branchId).param("r", reason).param("f", from.db()).param("t", to.db()).update()

    /** A schedule was deleted: its future OPEN slots close (SCHEDULE_CHANGE). Booked ones stay; the manager decides. */
    @Transactional
    fun closeScheduleSlots(branchId: UUID, s: ScheduleResponse): Int = setScheduleSlots(branchId, s, "OPEN", "CLOSED", "SCHEDULE_CHANGE")

    /** A schedule was created: slots an earlier schedule change closed for the same weekday and times open again. */
    @Transactional
    fun reopenScheduleSlots(branchId: UUID, s: ScheduleResponse): Int = setScheduleSlots(branchId, s, "CLOSED", "OPEN", null)

    private fun setScheduleSlots(branchId: UUID, s: ScheduleResponse, whenStatus: String, newStatus: String, reason: String?): Int {
        val tz = clock.zone(branchId).id
        return jdbc.sql(
            """UPDATE slots SET status = :ns, closed_reason = :r
               WHERE doctor_id = :d AND status = :ws AND starts_at > now()
               AND (:ws <> 'CLOSED' OR closed_reason = 'SCHEDULE_CHANGE')
               AND EXTRACT(ISODOW FROM starts_at AT TIME ZONE :tz) = :w
               AND (starts_at AT TIME ZONE :tz)::time >= :st AND (ends_at AT TIME ZONE :tz)::time <= :en
               AND (starts_at AT TIME ZONE :tz)::date BETWEEN :vf AND :vt""",
        ).param("ns", newStatus).param("r", reason).param("d", s.doctorId).param("ws", whenStatus).param("tz", tz).param("w", s.weekday)
            .param("st", s.startTime).param("en", s.endTime).param("vf", s.validFrom).param("vt", s.validTo ?: FOREVER).update()
    }

    /** Patients see only bookable slots; staff see every status. Always limited to the caller's branch. */
    @Transactional(readOnly = true)
    fun list(doctorId: UUID, from: Instant?, to: Instant?, pageable: Pageable): PageResponse<SlotResponse> {
        val me = current.user()
        val doctor = current.inMyBranch(doctorId)
        if (doctor.role != Role.DOCTOR) throw NotFoundException("doctor")
        val start = maxOf(from ?: Instant.now(), if (me.role == Role.PATIENT) Instant.now() else Instant.EPOCH)
        val end = to ?: start.plusSeconds(props.booking.slotHorizonDays * 86400L)
        if (!end.isAfter(start) || end.isAfter(start.plusSeconds(62 * 86400L))) throw BadRequestException("invalid-range")
        val where = StringBuilder("slots s WHERE s.doctor_id = :d AND s.starts_at >= :f AND s.starts_at < :t")
        if (me.role == Role.PATIENT) {
            where.append(" AND s.status = 'OPEN' AND NOT EXISTS (SELECT 1 FROM waiting_list w WHERE w.offered_slot_id = s.id AND w.status = 'OFFERED' AND w.offer_expires_at > now() AND w.patient_id <> :me)")
        }
        val params = mutableMapOf<String, Any?>("d" to doctorId, "f" to start.db(), "t" to end.db())
        if (me.role == Role.PATIENT) params["me"] = me.id
        return jdbc.page("s.id, s.doctor_id, s.starts_at, s.ends_at, s.status, s.closed_reason", where.toString(), params, "s.starts_at", pageable, mapper)
    }

    @Transactional
    @Audited(action = "SLOT_CLOSED", entityType = "SLOT", entityId = "#p0")
    fun closeManually(slotId: UUID) {
        val slot = lockInBranch(slotId)
        if (slot.second != "OPEN") throw ConflictException("slot-not-open")
        jdbc.sql("UPDATE slots SET status = 'CLOSED', closed_reason = 'MANUAL' WHERE id = :id").param("id", slotId).update()
    }

    @Transactional
    @Audited(action = "SLOT_REOPENED", entityType = "SLOT", entityId = "#p0")
    fun reopenManually(slotId: UUID) {
        val slot = lockInBranch(slotId)
        if (slot.second != "CLOSED" || slot.third != "MANUAL") throw ConflictException("slot-not-closed-manually")
        jdbc.sql("UPDATE slots SET status = 'OPEN', closed_reason = NULL WHERE id = :id").param("id", slotId).update()
    }

    @Transactional
    @Audited(action = "SLOTS_GENERATED", entityType = "USER", entityId = "#p0")
    fun generateFor(doctorId: UUID, from: LocalDate, to: LocalDate): Int {
        current.user()
        val doctor = current.inMyBranch(doctorId)
        if (doctor.role != Role.DOCTOR) throw NotFoundException("doctor")
        if (to.isBefore(from) || to.isAfter(from.plusDays(92))) throw BadRequestException("invalid-range")
        return generate(doctorId, from, to)
    }

    private fun lockInBranch(slotId: UUID): Triple<UUID, String, String?> {
        val me = current.user()
        return jdbc.sql("SELECT id, status, closed_reason FROM slots WHERE id = :id AND branch_id = :b FOR UPDATE")
            .param("id", slotId).param("b", me.branchId)
            .query { rs, _ -> Triple(rs.uuid("id")!!, rs.getString("status"), rs.getString("closed_reason")) }.optional()
            .orElseThrow { NotFoundException("slot") }
    }
}
