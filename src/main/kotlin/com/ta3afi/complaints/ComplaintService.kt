package com.ta3afi.complaints

import com.ta3afi.common.audit.AuditDetails
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.common.persistence.date
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.User
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class FeedbackRequest(
    @field:NotNull @field:Min(1) @field:Max(5) val rating: Int?,
    @field:Size(max = 2000) val comment: String? = null,
    @field:Size(max = 4000) val complaint: String? = null,
)

data class FeedbackResponse(val id: UUID, val rating: Int, val complaintRecorded: Boolean)

data class StatusRequest(@field:NotNull @field:Pattern(regexp = "UNDER_REVIEW|RESOLVED") val status: String?, @field:Size(max = 2000) val resolutionNote: String? = null)

data class NoteRequest(@field:NotBlank @field:Size(max = 2000) val note: String?)

sealed interface ComplaintView { val id: UUID }

/** Everything a doctor may know. Dates without a time, so a complaint cannot be matched to a session by the clock. */
data class DoctorComplaint(override val id: UUID, val body: String, val status: String, val createdOn: LocalDate, val updatedOn: LocalDate) : ComplaintView

data class ComplaintNote(val note: String, val authorId: UUID, val createdAt: Instant?)

data class ManagerComplaint(
    override val id: UUID, val body: String, val status: String, val appointmentId: UUID, val patientId: UUID, val patientFirstName: String,
    val patientLastName: String, val doctorId: UUID, val resolutionNote: String?, val createdAt: Instant?, val resolvedAt: Instant?,
    val notes: List<ComplaintNote> = emptyList(),
) : ComplaintView

@Service
class ComplaintService(private val jdbc: JdbcClient, private val current: CurrentUserService, private val inbox: NotificationInbox) {

    /** Design rule 7: the patient's own completed appointment, rated once. */
    @Transactional
    fun submit(appointmentId: UUID, req: FeedbackRequest): FeedbackResponse {
        val me = current.user()
        val (doctorId, status) = jdbc.sql("SELECT doctor_id, status FROM appointments WHERE id = :id AND patient_id = :p")
            .param("id", appointmentId).param("p", me.id).query { rs, _ -> rs.uuid("doctor_id")!! to rs.getString("status") }
            .optional().orElseThrow { NotFoundException("appointment") }
        if (status != "COMPLETED") throw ConflictException("appointment-not-completed")
        val id = try {
            jdbc.sql("INSERT INTO session_feedback (branch_id, appointment_id, patient_id, doctor_id, rating, comment) VALUES (:b, :a, :p, :d, :r, :c) RETURNING id")
                .param("b", me.branchId).param("a", appointmentId).param("p", me.id).param("d", doctorId).param("r", req.rating)
                .param("c", req.comment?.trim()?.ifBlank { null }).query(UUID::class.java).single()
        } catch (e: DuplicateKeyException) {
            throw ConflictException("already-rated")
        }
        val text = req.complaint?.trim()?.ifBlank { null }
        if (text != null) {
            val complaint = jdbc.sql("INSERT INTO complaints (branch_id, appointment_id, patient_id, doctor_id, body) VALUES (:b, :a, :p, :d, :t) RETURNING id")
                .param("b", me.branchId).param("a", appointmentId).param("p", me.id).param("d", doctorId).param("t", text).query(UUID::class.java).single()
            inbox.notifyManagers(me.branchId, "COMPLAINT_NEW", "complaint-new", data = mapOf("complaintId" to complaint.toString()))
        }
        return FeedbackResponse(id, req.rating!!, text != null)
    }

    @Transactional(readOnly = true)
    fun list(status: String?, pageable: Pageable): PageResponse<ComplaintView> {
        val me = current.user()
        val params = mutableMapOf<String, Any?>("b" to me.branchId, "me" to me.id)
        val filter = if (status != null) { params["s"] = status; " AND c.status = :s" } else ""
        // Design rule 8: a doctor's query touches only the view, which has no patient or appointment column.
        return if (me.role == Role.DOCTOR) {
            jdbc.page(DOCTOR_COLS, "complaints_for_doctor c WHERE c.branch_id = :b AND c.doctor_id = :me$filter", params, "c.created_at::date DESC, c.id", pageable, doctorMapper)
        } else {
            jdbc.page(MANAGER_COLS, "$MANAGER_FROM WHERE c.branch_id = :b$filter", params, "c.created_at DESC, c.id", pageable, RowMapper<ComplaintView> { rs, n -> managerMapper.mapRow(rs, n)!! })
        }
    }

    @Transactional(readOnly = true)
    fun get(id: UUID): ComplaintView {
        val me = current.user()
        if (me.role == Role.DOCTOR) {
            return jdbc.sql("SELECT $DOCTOR_COLS FROM complaints_for_doctor c WHERE c.id = :id AND c.branch_id = :b AND c.doctor_id = :me")
                .param("id", id).param("b", me.branchId).param("me", me.id).query(doctorMapper).optional().orElseThrow { NotFoundException("complaint") }
        }
        val notes = jdbc.sql("SELECT note, author_id, created_at FROM complaint_notes WHERE complaint_id = :id ORDER BY created_at")
            .param("id", id).query { rs, _ -> ComplaintNote(rs.getString("note"), rs.uuid("author_id")!!, rs.instant("created_at")) }.list()
        return managerRow(id, me).copy(notes = notes)
    }

    @Transactional
    @Audited(action = "COMPLAINT_STATUS_CHANGED", entityType = "COMPLAINT", entityId = "#p0")
    fun changeStatus(id: UUID, req: StatusRequest): ComplaintView {
        val me = current.user()
        val before = jdbc.sql("SELECT status FROM complaints WHERE id = :id AND branch_id = :b FOR UPDATE").param("id", id).param("b", me.branchId)
            .query(String::class.java).optional().orElseThrow { NotFoundException("complaint") }
        if (before == "RESOLVED") throw ConflictException("complaint-resolved")
        val note = req.resolutionNote?.trim()?.ifBlank { null }
        if (req.status == "RESOLVED") {
            if (note == null) throw BadRequestException("resolution-note-required")
            jdbc.sql("UPDATE complaints SET status = 'RESOLVED', resolution_note = :n, resolved_by = :by, resolved_at = now() WHERE id = :id")
                .param("n", note).param("by", me.id).param("id", id).update()
        } else {
            jdbc.sql("UPDATE complaints SET status = 'UNDER_REVIEW' WHERE id = :id").param("id", id).update()
        }
        AuditDetails.put("fromStatus", before)
        AuditDetails.put("toStatus", req.status)
        return managerRow(id, me)
    }

    @Transactional
    fun addNote(id: UUID, note: String) {
        val me = current.user()
        managerRow(id, me)
        jdbc.sql("INSERT INTO complaint_notes (complaint_id, author_id, note) VALUES (:c, :a, :n)").param("c", id).param("a", me.id).param("n", note.trim()).update()
    }

    private fun managerRow(id: UUID, me: User): ManagerComplaint =
        jdbc.sql("SELECT $MANAGER_COLS FROM $MANAGER_FROM WHERE c.id = :id AND c.branch_id = :b").param("id", id).param("b", me.branchId)
            .query(managerMapper).optional().orElseThrow { NotFoundException("complaint") }

    private val doctorMapper = RowMapper<ComplaintView> { rs, _ ->
        DoctorComplaint(rs.uuid("id")!!, rs.getString("body"), rs.getString("status"), rs.date("created_on")!!, rs.date("updated_on")!!)
    }

    private val managerMapper = RowMapper<ManagerComplaint> { rs, _ ->
        ManagerComplaint(
            rs.uuid("id")!!, rs.getString("body"), rs.getString("status"), rs.uuid("appointment_id")!!, rs.uuid("patient_id")!!,
            rs.getString("first_name"), rs.getString("last_name"), rs.uuid("doctor_id")!!, rs.getString("resolution_note"),
            rs.instant("created_at"), rs.instant("resolved_at"),
        )
    }

    private companion object {
        const val DOCTOR_COLS = "c.id, c.body, c.status, c.created_at::date AS created_on, c.updated_at::date AS updated_on"
        const val MANAGER_COLS = "c.id, c.body, c.status, c.appointment_id, c.patient_id, u.first_name, u.last_name, c.doctor_id, c.resolution_note, c.created_at, c.resolved_at"
        const val MANAGER_FROM = "complaints c JOIN users u ON u.id = c.patient_id"
    }
}
