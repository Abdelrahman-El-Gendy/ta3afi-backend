package com.ta3afi.leave

import com.ta3afi.booking.BranchClock
import com.ta3afi.booking.NOT_STARTED
import com.ta3afi.booking.SlotService
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.common.persistence.date
import com.ta3afi.common.persistence.db
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.User
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class LeaveRequestBody(
    @field:NotNull val startDate: LocalDate?,
    @field:NotNull val endDate: LocalDate?,
    @field:Pattern(regexp = "ANNUAL|SICK|UNPAID|OTHER") val type: String = "ANNUAL",
    @field:NotBlank @field:Size(max = 1000) val reason: String? = null,
)

data class DeclineRequest(@field:NotBlank @field:Size(max = 500) val reason: String?)

data class LeaveResponse(
    val id: UUID, val requesterId: UUID, val firstName: String, val lastName: String, val type: String, val startDate: LocalDate,
    val endDate: LocalDate, val reason: String?, val status: String, val declineReason: String?, val createdAt: Instant?,
)

@Service
class LeaveService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val slots: SlotService,
    private val clock: BranchClock,
    private val inbox: NotificationInbox,
) {
    @Transactional
    fun request(body: LeaveRequestBody): LeaveResponse {
        val me = current.user()
        val from = body.startDate!!
        val to = body.endDate!!
        if (to.isBefore(from) || to.isAfter(from.plusDays(365))) throw BadRequestException("invalid-range")
        if (from.isBefore(clock.today(me.branchId))) throw BadRequestException("leave-in-past")
        val id = try {
            jdbc.sql("INSERT INTO leave_requests (branch_id, requester_id, leave_type, start_date, end_date, reason) VALUES (:b, :u, :t, :s, :e, :r) RETURNING id")
                .param("b", me.branchId).param("u", me.id).param("t", body.type).param("s", from).param("e", to)
                .param("r", body.reason!!.trim()).query(UUID::class.java).single()
        } catch (e: DataIntegrityViolationException) {
            throw ConflictException("leave-overlap") // leave_no_overlap
        }
        inbox.notifyManagers(me.branchId, "LEAVE_REQUESTED", "leave-requested", mapOf("name" to me.fullName), mapOf("leaveId" to id.toString()))
        return byId(id)
    }

    @Transactional
    fun cancel(id: UUID): LeaveResponse {
        val me = current.user()
        val row = lock(id, me.branchId)
        if (row.requesterId != me.id) throw NotFoundException("leave-request")
        if (row.status != "PENDING") throw ConflictException("leave-already-decided")
        jdbc.sql("UPDATE leave_requests SET status = 'CANCELLED' WHERE id = :id").param("id", id).update()
        return byId(id)
    }

    /** Design rule 6: the doctor's slots close, booked appointments join the reassignment queue, patients are told. */
    @Transactional
    @Audited(action = "LEAVE_APPROVED", entityType = "LEAVE_REQUEST", entityId = "#p0")
    fun approve(id: UUID): LeaveResponse {
        val me = current.user()
        val row = decide(id, me, "APPROVED", null)
        val requester = jdbc.sql("SELECT role FROM users WHERE id = :id").param("id", row.requesterId).query(String::class.java).single()
        if (requester == Role.DOCTOR.name) {
            val from = clock.dayRange(me.branchId, row.startDate).first
            val to = clock.dayRange(me.branchId, row.endDate).second
            val conflicts = jdbc.sql(
                """SELECT count(*) FROM appointments a JOIN slots s ON s.id = a.slot_id WHERE a.doctor_id = :d AND a.status IN (:open)
                   AND s.starts_at >= :f AND s.starts_at < :t AND s.starts_at > now()""",
            ).param("d", row.requesterId).param("open", NOT_STARTED).param("f", from.db()).param("t", to.db()).query(Int::class.javaObjectType).single()
            slots.closeRange(me.branchId, row.requesterId, from, to, "LEAVE")
            if (conflicts > 0) {
                inbox.notifyManagers(me.branchId, "LEAVE_CONFLICTS", "leave-conflicts", mapOf("count" to conflicts.toString()), mapOf("leaveId" to id.toString()))
            }
        }
        jdbc.sql("UPDATE attendance_records SET status = 'ON_LEAVE', leave_request_id = :l WHERE user_id = :u AND work_date BETWEEN :s AND :e AND status IN ('PENDING','ABSENT')")
            .param("l", id).param("u", row.requesterId).param("s", row.startDate).param("e", row.endDate).update()
        // A day already marked late becomes an ordinary attended day; a deduction the manager has not decided is waived.
        jdbc.sql(
            """UPDATE lateness_penalties SET status = 'WAIVED', decided_by = :by, decided_at = now(), decision_note = 'Approved leave'
               WHERE status = 'PROPOSED' AND attendance_id IN (SELECT id FROM attendance_records WHERE user_id = :u AND work_date BETWEEN :s AND :e)""",
        ).param("by", me.id).param("u", row.requesterId).param("s", row.startDate).param("e", row.endDate).update()
        jdbc.sql("UPDATE attendance_records SET status = 'PRESENT', late_minutes = 0, leave_request_id = :l WHERE user_id = :u AND work_date BETWEEN :s AND :e AND status = 'LATE'")
            .param("l", id).param("u", row.requesterId).param("s", row.startDate).param("e", row.endDate).update()
        inbox.notify(row.requesterId, me.branchId, "LEAVE_APPROVED", "leave-approved", mapOf("from" to row.startDate.toString(), "to" to row.endDate.toString()))
        return byId(id)
    }

    @Transactional
    @Audited(action = "LEAVE_DECLINED", entityType = "LEAVE_REQUEST", entityId = "#p0")
    fun decline(id: UUID, reason: String): LeaveResponse {
        val me = current.user()
        val row = decide(id, me, "DECLINED", reason.trim())
        inbox.notify(row.requesterId, me.branchId, "LEAVE_DECLINED", "leave-declined", mapOf("reason" to reason.trim()))
        return byId(id)
    }

    /** A doctor also sees (read-only) the requests of the assistant linked to them; only the manager decides. */
    @Transactional(readOnly = true)
    fun list(status: String?, pageable: Pageable): PageResponse<LeaveResponse> {
        val me = current.user()
        val scope = when (me.role) {
            Role.MANAGER -> "TRUE"
            Role.DOCTOR -> "(l.requester_id = :me OR l.requester_id IN (SELECT assistant_id FROM doctor_assistants WHERE doctor_id = :me AND unassigned_at IS NULL))"
            else -> "l.requester_id = :me"
        }
        val params = mutableMapOf<String, Any?>("b" to me.branchId, "me" to me.id)
        var from = "$FROM WHERE l.branch_id = :b AND $scope"
        if (status != null) { from += " AND l.status = :s"; params["s"] = status }
        return jdbc.page(COLS, from, params, "l.start_date DESC, l.id", pageable, mapper)
    }

    private fun decide(id: UUID, me: User, status: String, declineReason: String?): LeaveResponse {
        val row = lock(id, me.branchId)
        if (row.status != "PENDING") throw ConflictException("leave-already-decided")
        jdbc.sql("UPDATE leave_requests SET status = :s, decided_by = :by, decided_at = now(), decline_reason = :r WHERE id = :id")
            .param("s", status).param("by", me.id).param("r", declineReason).param("id", id).update()
        return row
    }

    private fun lock(id: UUID, branchId: UUID): LeaveResponse =
        jdbc.sql("SELECT $COLS FROM $FROM WHERE l.id = :id AND l.branch_id = :b FOR UPDATE OF l").param("id", id).param("b", branchId)
            .query(mapper).optional().orElseThrow { NotFoundException("leave-request") }

    private fun byId(id: UUID) = jdbc.sql("SELECT $COLS FROM $FROM WHERE l.id = :id").param("id", id).query(mapper).single()

    private val mapper = RowMapper<LeaveResponse> { rs, _ ->
        LeaveResponse(
            rs.uuid("id")!!, rs.uuid("requester_id")!!, rs.getString("first_name"), rs.getString("last_name"), rs.getString("leave_type"),
            rs.date("start_date")!!, rs.date("end_date")!!, rs.getString("reason"), rs.getString("status"), rs.getString("decline_reason"), rs.instant("created_at"),
        )
    }

    private companion object {
        const val COLS = "l.id, l.requester_id, u.first_name, u.last_name, l.leave_type, l.start_date, l.end_date, l.reason, l.status, l.decline_reason, l.created_at"
        const val FROM = "leave_requests l JOIN users u ON u.id = l.requester_id"
    }
}
