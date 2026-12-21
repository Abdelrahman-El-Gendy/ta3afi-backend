package com.ta3afi.sessions

import com.fasterxml.jackson.annotation.JsonInclude
import com.ta3afi.booking.AppointmentEvents
import com.ta3afi.booking.PersonRef
import com.ta3afi.booking.forbidden
import com.ta3afi.common.audit.SensitiveRead
import com.ta3afi.common.crypto.FieldCipher
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.persistence.db
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.User
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Design rule 9: medical data is readable only by the treating doctor, meaning a doctor who has (or had) a live or
 * completed appointment with that patient (`idx_appointments_doctor_patient`).
 */
@Component
class TreatingDoctors(private val jdbc: JdbcClient) {
    fun isTreating(doctorId: UUID, patientId: UUID): Boolean =
        jdbc.sql("SELECT EXISTS (SELECT 1 FROM appointments WHERE doctor_id = :d AND patient_id = :p AND status NOT IN ('CANCELLED','NO_SHOW','REASSIGN_NEEDED'))")
            .param("d", doctorId).param("p", patientId).query(Boolean::class.javaObjectType).single()

    fun require(doctorId: UUID, patientId: UUID) {
        if (!isTreating(doctorId, patientId)) forbidden()
    }
}

data class SessionNotesRequest(
    @field:Size(max = 20000) val clinicalNotes: String? = null,
    @field:Size(max = 2000) val managerSummary: String? = null,
)

data class MetricInput(
    @field:NotNull @field:Pattern(regexp = "PAIN_LEVEL|RANGE_OF_MOTION|STRENGTH|OTHER") val type: String?,
    @field:Size(max = 100) val bodyArea: String? = null,
    @field:NotNull val value: BigDecimal?,
    @field:Size(max = 20) val unit: String? = null,
)

data class CompleteSessionRequest(
    @field:Size(max = 20000) val clinicalNotes: String? = null,
    @field:Size(max = 2000) val managerSummary: String? = null,
    @field:Valid @field:Size(max = 20) val metrics: List<MetricInput> = emptyList(),
)

data class MetricResponse(
    val id: UUID, val type: String, val bodyArea: String?, val value: BigDecimal, val unit: String?,
    val sessionId: UUID?, val planId: UUID?, val recordedAt: Instant,
)

/**
 * A session as the caller may read it. The treating doctor gets the clinical notes; a manager gets only the
 * summary the doctor wrote for them, and the session's metrics only when a complaint is on file. Notes are never
 * returned to anyone but the doctor who wrote them.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class SessionResponse(
    val id: UUID,
    val appointmentId: UUID,
    val patientId: UUID,
    val patient: PersonRef,
    val doctor: PersonRef,
    val startedAt: Instant?,
    val endedAt: Instant?,
    val managerSummary: String?,
    val clinicalNotes: String?,
    val complaintOnFile: Boolean?,
    val metrics: List<MetricResponse>?,
)

data class HistoryItem(
    val sessionId: UUID, val appointmentId: UUID, val doctor: PersonRef, val startedAt: Instant?, val endedAt: Instant?,
    /** True for the caller's own sessions; only those carry their clinical notes. */
    val own: Boolean, val clinicalNotes: String?,
)

private data class SessionRow(
    val id: UUID, val appointmentId: UUID, val branchId: UUID, val patientId: UUID, val doctorId: UUID, val startedAt: Instant?, val endedAt: Instant?,
    val notes: ByteArray?, val keyVersion: Int, val summary: String?, val pf: String, val pl: String, val df: String, val dl: String,
)

@Service
class SessionService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val cipher: FieldCipher,
    private val events: AppointmentEvents,
    private val metrics: MetricsService,
    private val treating: TreatingDoctors,
) {
    private val mapper = RowMapper<SessionRow> { rs, _ ->
        SessionRow(
            rs.uuid("id")!!, rs.uuid("appointment_id")!!, rs.uuid("branch_id")!!, rs.uuid("patient_id")!!, rs.uuid("doctor_id")!!,
            rs.instant("started_at"), rs.instant("ended_at"), rs.getBytes("clinical_notes_enc"), rs.getInt("encryption_key_version"),
            rs.getString("manager_summary"), rs.getString("pf"), rs.getString("pl"), rs.getString("df"), rs.getString("dl"),
        )
    }

    /** The doctor starts the session of a patient who has arrived (QR scan). Repeating the call returns the same session. */
    @Transactional
    fun start(appointmentId: UUID): SessionResponse {
        val me = current.user()
        val appt = jdbc.sql("SELECT id, patient_id, status FROM appointments WHERE id = :id AND doctor_id = :me AND branch_id = :b FOR UPDATE")
            .param("id", appointmentId).param("me", me.id).param("b", me.branchId)
            .query { rs, _ -> Triple(rs.uuid("id")!!, rs.uuid("patient_id")!!, rs.getString("status")) }.optional().orElseThrow { NotFoundException("appointment") }
        existingForAppointment(appointmentId)?.let { return toResponse(it, me, withNotes = false) }
        if (appt.third != "ARRIVED") throw ConflictException("invalid-appointment-state")
        val id = jdbc.sql(
            "INSERT INTO treatment_sessions (branch_id, appointment_id, patient_id, doctor_id, started_at, created_by) VALUES (:b, :a, :p, :d, now(), :d) RETURNING id",
        ).param("b", me.branchId).param("a", appointmentId).param("p", appt.second).param("d", me.id).query(UUID::class.java).single()
        jdbc.sql("UPDATE appointments SET status = 'IN_PROGRESS', version = version + 1 WHERE id = :id").param("id", appointmentId).update()
        events.record(appointmentId, "SESSION_STARTED", "ARRIVED", "IN_PROGRESS", me.id)
        return toResponse(load(id), me, withNotes = false)
    }

    @Transactional
    fun updateNotes(sessionId: UUID, req: SessionNotesRequest): SessionResponse {
        val me = current.user()
        val s = lockOwn(sessionId, me)
        write(s, req.clinicalNotes, req.managerSummary)
        return toResponse(load(sessionId), me, withNotes = false) // notes come back only through the logged read
    }

    @Transactional
    fun complete(sessionId: UUID, req: CompleteSessionRequest): SessionResponse {
        val me = current.user()
        val s = lockOwn(sessionId, me)
        if (s.endedAt != null) throw ConflictException("session-already-completed")
        write(s, req.clinicalNotes, req.managerSummary)
        jdbc.sql("UPDATE treatment_sessions SET ended_at = now() WHERE id = :id").param("id", sessionId).update()
        jdbc.sql("UPDATE appointments SET status = 'COMPLETED', version = version + 1 WHERE id = :id AND status = 'IN_PROGRESS'").param("id", s.appointmentId).update()
        events.record(s.appointmentId, "SESSION_COMPLETED", "IN_PROGRESS", "COMPLETED", me.id)
        req.metrics.forEach { metrics.insert(s.branchId, s.patientId, me.id!!, sessionId, null, it, Instant.now()) }
        return toResponse(load(sessionId), me, withNotes = false)
    }

    /** Not read-only: the sensitive-access row is written in this transaction. */
    @Transactional
    @SensitiveRead(resource = "TREATMENT_SESSION", patient = "#result.patientId", resourceId = "#result.id")
    fun get(sessionId: UUID): SessionResponse {
        val me = current.user()
        val s = load(sessionId, me.branchId)
        if (me.role == Role.DOCTOR && s.doctorId != me.id) forbidden()
        return toResponse(s, me, withNotes = me.role == Role.DOCTOR)
    }

    /** The patient's sessions with every doctor, newest first. Only a treating doctor reads it; only their own sessions show notes. */
    @Transactional
    @SensitiveRead(resource = "PATIENT_HISTORY", patient = "#p0")
    fun history(patientId: UUID, pageable: Pageable): PageResponse<HistoryItem> {
        val me = current.user()
        val patient = current.inMyBranch(patientId)
        if (patient.role != Role.PATIENT) throw NotFoundException("patient")
        treating.require(me.id!!, patientId)
        val page = jdbc.page(
            COLS, "$FROM WHERE t.patient_id = :p AND t.branch_id = :b", mapOf("p" to patientId, "b" to me.branchId),
            "COALESCE(t.started_at, t.created_at) DESC, t.id", pageable, mapper,
        )
        return PageResponse(
            page.items.map {
                val own = it.doctorId == me.id
                HistoryItem(it.id, it.appointmentId, PersonRef(it.doctorId, it.df, it.dl), it.startedAt, it.endedAt, own, if (own) notes(it) else null)
            },
            page.page, page.size, page.totalElements, page.totalPages,
        )
    }

    private fun write(s: SessionRow, notes: String?, summary: String?) {
        if (notes != null) {
            jdbc.sql("UPDATE treatment_sessions SET clinical_notes_enc = :n, encryption_key_version = :v WHERE id = :id")
                .param("n", cipher.encrypt(notes.ifBlank { null }, aad(s.appointmentId))).param("v", FieldCipher.CURRENT_VERSION).param("id", s.id).update()
        }
        if (summary != null) {
            jdbc.sql("UPDATE treatment_sessions SET manager_summary = :m WHERE id = :id").param("m", summary.trim().ifBlank { null }).param("id", s.id).update()
        }
    }

    private fun toResponse(s: SessionRow, me: User, withNotes: Boolean): SessionResponse {
        val manager = me.role == Role.MANAGER
        val complaint = if (manager) complaintOnFile(s.patientId, s.doctorId) else null
        return SessionResponse(
            s.id, s.appointmentId, s.patientId, PersonRef(s.patientId, s.pf, s.pl), PersonRef(s.doctorId, s.df, s.dl), s.startedAt, s.endedAt,
            managerSummary = s.summary, clinicalNotes = if (withNotes) notes(s) else null,
            complaintOnFile = complaint,
            metrics = if (complaint == true) metrics.forSession(s.id) else null,
        )
    }

    private fun notes(s: SessionRow): String? = cipher.decrypt(s.notes, aad(s.appointmentId), s.keyVersion)

    private fun aad(appointmentId: UUID) = "treatment_sessions.clinical_notes:$appointmentId"

    /** One scope for sessions and plans: a complaint of this patient against this doctor. */
    private fun complaintOnFile(patientId: UUID, doctorId: UUID): Boolean =
        jdbc.sql("SELECT EXISTS (SELECT 1 FROM complaints WHERE patient_id = :p AND doctor_id = :d)").param("p", patientId).param("d", doctorId).query(Boolean::class.javaObjectType).single()

    private fun existingForAppointment(appointmentId: UUID): SessionRow? =
        jdbc.sql("SELECT $COLS FROM $FROM WHERE t.appointment_id = :a").param("a", appointmentId).query(mapper).optional().orElse(null)

    private fun load(id: UUID, branchId: UUID? = null): SessionRow {
        val sql = StringBuilder("SELECT $COLS FROM $FROM WHERE t.id = :id")
        if (branchId != null) sql.append(" AND t.branch_id = :b")
        var q = jdbc.sql(sql.toString()).param("id", id)
        if (branchId != null) q = q.param("b", branchId)
        return q.query(mapper).optional().orElseThrow { NotFoundException("session") }
    }

    private fun lockOwn(id: UUID, me: User): SessionRow {
        val s = jdbc.sql("SELECT $COLS FROM $FROM WHERE t.id = :id AND t.doctor_id = :me AND t.branch_id = :b FOR UPDATE OF t")
            .param("id", id).param("me", me.id).param("b", me.branchId).query(mapper).optional().orElseThrow { NotFoundException("session") }
        return s
    }

    private companion object {
        const val COLS = "t.id, t.appointment_id, t.branch_id, t.patient_id, t.doctor_id, t.started_at, t.ended_at, t.clinical_notes_enc, t.encryption_key_version, " +
            "t.manager_summary, p.first_name AS pf, p.last_name AS pl, d.first_name AS df, d.last_name AS dl"
        const val FROM = "treatment_sessions t JOIN users p ON p.id = t.patient_id JOIN users d ON d.id = t.doctor_id"
    }
}

data class RecordMetricRequest(
    @field:NotNull @field:Pattern(regexp = "PAIN_LEVEL|RANGE_OF_MOTION|STRENGTH|OTHER") val type: String?,
    @field:Size(max = 100) val bodyArea: String? = null,
    @field:NotNull val value: BigDecimal?,
    @field:Size(max = 20) val unit: String? = null,
    val sessionId: UUID? = null,
    val planId: UUID? = null,
    val recordedAt: Instant? = null,
)

/** Progress metrics (pain level, range of motion, strength) per patient, for the charts. */
@Service
class MetricsService(private val jdbc: JdbcClient, private val current: CurrentUserService, private val treating: TreatingDoctors) {
    private val mapper = RowMapper<MetricResponse> { rs, _ ->
        MetricResponse(
            rs.uuid("id")!!, rs.getString("metric_type"), rs.getString("body_area"), rs.getBigDecimal("value"), rs.getString("unit"),
            rs.uuid("treatment_session_id"), rs.uuid("plan_id"), rs.instant("recorded_at")!!,
        )
    }

    fun insert(branchId: UUID, patientId: UUID, by: UUID, sessionId: UUID?, planId: UUID?, m: MetricInput, at: Instant): UUID {
        val value = m.value!!
        if (m.type == "PAIN_LEVEL" && (value < BigDecimal.ZERO || value > BigDecimal.TEN)) throw BadRequestException("invalid-metric")
        if (value.abs() > MAX_VALUE) throw BadRequestException("invalid-metric")
        return jdbc.sql(
            """INSERT INTO progress_metrics (branch_id, patient_id, treatment_session_id, plan_id, metric_type, body_area, value, unit, recorded_by, recorded_at)
               VALUES (:b, :p, :s, :pl, :t, :a, :v, :u, :by, :at) RETURNING id""",
        ).param("b", branchId).param("p", patientId).param("s", sessionId).param("pl", planId).param("t", m.type).param("a", m.bodyArea?.trim()?.ifBlank { null })
            .param("v", value).param("u", m.unit?.trim()?.ifBlank { null }).param("by", by).param("at", at.db()).query(UUID::class.java).single()
    }

    @Transactional
    fun record(patientId: UUID, req: RecordMetricRequest): MetricResponse {
        val me = current.user()
        val patient = current.inMyBranch(patientId)
        if (patient.role != Role.PATIENT) throw NotFoundException("patient")
        treating.require(me.id!!, patientId)
        req.sessionId?.let {
            val ok = jdbc.sql("SELECT EXISTS (SELECT 1 FROM treatment_sessions WHERE id = :s AND patient_id = :p AND doctor_id = :d)").param("s", it).param("p", patientId).param("d", me.id)
                .query(Boolean::class.javaObjectType).single()
            if (!ok) throw NotFoundException("session")
        }
        req.planId?.let {
            val ok = jdbc.sql("SELECT EXISTS (SELECT 1 FROM treatment_plans WHERE id = :s AND patient_id = :p AND doctor_id = :d)").param("s", it).param("p", patientId).param("d", me.id)
                .query(Boolean::class.javaObjectType).single()
            if (!ok) throw NotFoundException("plan")
        }
        val at = req.recordedAt?.also { if (it.isAfter(Instant.now().plusSeconds(300))) throw BadRequestException("invalid-metric") } ?: Instant.now()
        val id = insert(me.branchId, patientId, me.id!!, req.sessionId, req.planId, MetricInput(req.type, req.bodyArea, req.value, req.unit), at)
        return jdbc.sql("SELECT * FROM progress_metrics WHERE id = :id").param("id", id).query(mapper).single()
    }

    @Transactional
    @SensitiveRead(resource = "PROGRESS_METRICS", patient = "#p0")
    fun listForDoctor(patientId: UUID, type: String?, pageable: Pageable): PageResponse<MetricResponse> {
        val me = current.user()
        val patient = current.inMyBranch(patientId)
        if (patient.role != Role.PATIENT) throw NotFoundException("patient")
        treating.require(me.id!!, patientId)
        return page(patientId, type, pageable)
    }

    @Transactional(readOnly = true)
    fun mine(type: String?, pageable: Pageable): PageResponse<MetricResponse> = page(current.user().id!!, type, pageable)

    fun forSession(sessionId: UUID): List<MetricResponse> =
        jdbc.sql("SELECT * FROM progress_metrics WHERE treatment_session_id = :s ORDER BY recorded_at, id").param("s", sessionId).query(mapper).list()

    private fun page(patientId: UUID, type: String?, pageable: Pageable): PageResponse<MetricResponse> {
        val params = mutableMapOf<String, Any?>("p" to patientId)
        val from = StringBuilder("progress_metrics WHERE patient_id = :p")
        if (type != null) {
            if (type !in TYPES) throw BadRequestException("invalid-metric")
            from.append(" AND metric_type = :t"); params["t"] = type
        }
        return jdbc.page("*", from.toString(), params, "recorded_at DESC, id", pageable, mapper)
    }

    private companion object {
        val MAX_VALUE = BigDecimal("999999")
        val TYPES = setOf("PAIN_LEVEL", "RANGE_OF_MOTION", "STRENGTH", "OTHER")
    }
}
