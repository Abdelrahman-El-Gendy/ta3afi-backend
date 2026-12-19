package com.ta3afi.sessions

import com.ta3afi.booking.AppointmentService
import com.ta3afi.booking.PersonRef
import com.ta3afi.booking.forbidden
import com.ta3afi.common.audit.AuditDetails
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.audit.SensitiveRead
import com.ta3afi.common.crypto.FieldCipher
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.shortOrNull
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID

data class HealthProfileRequest(
    @field:Size(max = 4000) val allergies: String? = null,
    @field:Size(max = 4000) val pastSurgeries: String? = null,
    @field:Size(max = 4000) val medications: String? = null,
)

data class HealthProfileResponse(
    val patientId: UUID, val allergies: String?, val pastSurgeries: String?, val medications: String?, val updatedAt: Instant?,
)

/**
 * Allergies, past surgeries and medications. Encrypted before they reach the database (AES-GCM, see [FieldCipher]).
 * The patient writes and reads their own; the only other reader is a treating doctor, and every such read is logged.
 */
@Service
class HealthProfileService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val cipher: FieldCipher,
    private val treating: TreatingDoctors,
) {
    @Transactional
    fun save(req: HealthProfileRequest): HealthProfileResponse {
        val me = current.user()
        val id = me.id!!
        jdbc.sql(
            """INSERT INTO patient_health_profiles (patient_id, allergies_enc, past_surgeries_enc, medications_enc, encryption_key_version, updated_by)
               VALUES (:p, :a, :s, :m, :v, :p)
               ON CONFLICT (patient_id) DO UPDATE SET allergies_enc = EXCLUDED.allergies_enc, past_surgeries_enc = EXCLUDED.past_surgeries_enc,
                 medications_enc = EXCLUDED.medications_enc, encryption_key_version = EXCLUDED.encryption_key_version, updated_by = EXCLUDED.updated_by""",
        ).param("p", id).param("a", enc(req.allergies, id, "allergies")).param("s", enc(req.pastSurgeries, id, "past_surgeries"))
            .param("m", enc(req.medications, id, "medications")).param("v", FieldCipher.CURRENT_VERSION).update()
        return read(id)
    }

    @Transactional(readOnly = true)
    fun mine(): HealthProfileResponse = read(current.user().id!!)

    @Transactional
    @SensitiveRead(resource = "HEALTH_PROFILE", patient = "#p0")
    fun forTreatingDoctor(patientId: UUID): HealthProfileResponse {
        val me = current.user()
        val patient = current.inMyBranch(patientId)
        if (patient.role != Role.PATIENT) throw NotFoundException("patient")
        treating.require(me.id!!, patientId)
        return read(patientId)
    }

    private fun enc(value: String?, patientId: UUID, column: String) = cipher.encrypt(value?.trim()?.ifBlank { null }, aad(patientId, column))

    private fun aad(patientId: UUID, column: String) = "patient_health_profiles.$column:$patientId"

    private fun read(patientId: UUID): HealthProfileResponse =
        jdbc.sql("SELECT allergies_enc, past_surgeries_enc, medications_enc, encryption_key_version, updated_at FROM patient_health_profiles WHERE patient_id = :p").param("p", patientId)
            .query { rs, _ ->
                val v = rs.getInt("encryption_key_version")
                HealthProfileResponse(
                    patientId, cipher.decrypt(rs.getBytes("allergies_enc"), aad(patientId, "allergies"), v),
                    cipher.decrypt(rs.getBytes("past_surgeries_enc"), aad(patientId, "past_surgeries"), v),
                    cipher.decrypt(rs.getBytes("medications_enc"), aad(patientId, "medications"), v), rs.instant("updated_at"),
                )
            }.optional().orElse(HealthProfileResponse(patientId, null, null, null, null))
}

// ---------------------------------------------------------------------------------------------- referrals

data class ReferralRequest(
    @field:NotNull val patientId: UUID?,
    val toDoctorId: UUID? = null,
    val toSpecialtyId: Short? = null,
    /** Non-clinical: the manager reads it. Medical detail stays in the clinical notes. */
    @field:NotBlank @field:Size(max = 500) val reason: String?,
) {
    @get:com.fasterxml.jackson.annotation.JsonIgnore
    @get:AssertTrue(message = "toDoctorId or toSpecialtyId is required")
    val hasTarget: Boolean get() = toDoctorId != null || toSpecialtyId != null
}

data class ApproveReferralRequest(
    /** Required when the referral names only a specialty. */
    val toDoctorId: UUID? = null,
    @field:Size(max = 500) val decisionNote: String? = null,
    /** Optionally move one of the patient's appointments with the referring doctor to a slot of the new doctor. */
    val appointmentId: UUID? = null,
    val slotId: UUID? = null,
)

data class RejectReferralRequest(@field:NotBlank @field:Size(max = 500) val decisionNote: String?)

data class ReferralResponse(
    val id: UUID, val patient: PersonRef, val fromDoctor: PersonRef, val toDoctor: PersonRef?, val toSpecialtyId: Short?,
    val reason: String, val status: String, val decisionNote: String?, val decidedAt: Instant?, val createdAt: Instant?,
)

private data class ReferralRow(
    val id: UUID, val branchId: UUID, val patientId: UUID, val fromId: UUID, val toId: UUID?, val toSpecialty: Short?, val status: String,
)

/** The doctor proposes, the manager decides. Approval picks the receiving doctor and may move an appointment to them in the same step. */
@Service
class ReferralService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val treating: TreatingDoctors,
    private val appointments: AppointmentService,
    private val inbox: NotificationInbox,
) {
    private val mapper = RowMapper<ReferralResponse> { rs, _ ->
        val to = rs.uuid("to_doctor_id")
        ReferralResponse(
            rs.uuid("id")!!, PersonRef(rs.uuid("patient_id")!!, rs.getString("pf"), rs.getString("pl")), PersonRef(rs.uuid("from_doctor_id")!!, rs.getString("ff"), rs.getString("fl")),
            to?.let { PersonRef(it, rs.getString("tf"), rs.getString("tl")) }, rs.shortOrNull("to_specialty_id"), rs.getString("reason"), rs.getString("status"),
            rs.getString("decision_note"), rs.instant("decided_at"), rs.instant("created_at"),
        )
    }

    @Transactional
    @Audited(action = "REFERRAL_PROPOSED", entityType = "REFERRAL", entityId = "#result.id")
    fun propose(req: ReferralRequest): ReferralResponse {
        val me = current.user()
        val patient = current.inMyBranch(req.patientId!!)
        if (patient.role != Role.PATIENT) throw NotFoundException("patient")
        treating.require(me.id!!, patient.id!!)
        req.toDoctorId?.let { requireDoctor(it, me.branchId, excluding = me.id!!) }
        req.toSpecialtyId?.let {
            if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM specialties WHERE id = :id AND is_active)").param("id", it).query(Boolean::class.javaObjectType).single()) throw BadRequestException("invalid-specialty-id")
        }
        val open = jdbc.sql("SELECT EXISTS (SELECT 1 FROM referrals WHERE patient_id = :p AND from_doctor_id = :d AND status = 'PROPOSED')").param("p", patient.id).param("d", me.id)
            .query(Boolean::class.javaObjectType).single()
        if (open) throw ConflictException("referral-open")
        val id = jdbc.sql(
            "INSERT INTO referrals (branch_id, patient_id, from_doctor_id, to_doctor_id, to_specialty_id, reason, created_by) VALUES (:b, :p, :f, :t, :s, :r, :f) RETURNING id",
        ).param("b", me.branchId).param("p", patient.id).param("f", me.id).param("t", req.toDoctorId).param("s", req.toSpecialtyId).param("r", req.reason!!.trim())
            .query(UUID::class.java).single()
        val managers = jdbc.sql("SELECT id FROM users WHERE branch_id = :b AND role = 'MANAGER' AND status = 'VERIFIED' AND deleted_at IS NULL").param("b", me.branchId).query(UUID::class.java).list().filterNotNull()
        managers.forEach { inbox.notify(it, me.branchId, "REFERRAL_PROPOSED", "referral-proposed", mapOf("doctor" to me.fullName, "patient" to patient.fullName), mapOf("referralId" to id.toString())) }
        return get(id)
    }

    @Transactional
    @Audited(action = "REFERRAL_APPROVED", entityType = "REFERRAL", entityId = "#p0")
    fun approve(id: UUID, req: ApproveReferralRequest): ReferralResponse {
        val me = current.user()
        val r = lock(id, me.branchId)
        if (r.status != "PROPOSED") throw ConflictException("invalid-referral-state")
        val toId = req.toDoctorId ?: r.toId ?: throw BadRequestException("doctor-required")
        requireDoctor(toId, r.branchId, excluding = r.fromId)
        if (r.toSpecialty != null) {
            val ok = jdbc.sql("SELECT EXISTS (SELECT 1 FROM doctor_specialties WHERE doctor_id = :d AND specialty_id = :s)").param("d", toId).param("s", r.toSpecialty).query(Boolean::class.javaObjectType).single()
            if (!ok) throw ConflictException("doctor-specialty-mismatch")
        }
        var reassigned = false
        if (req.appointmentId != null) {
            val slotId = req.slotId ?: throw BadRequestException("slot-required")
            val owns = jdbc.sql("SELECT EXISTS (SELECT 1 FROM appointments WHERE id = :a AND patient_id = :p AND doctor_id = :d AND branch_id = :b)")
                .param("a", req.appointmentId).param("p", r.patientId).param("d", r.fromId).param("b", r.branchId).query(Boolean::class.javaObjectType).single()
            if (!owns) throw NotFoundException("appointment")
            val slotDoctor = jdbc.sql("SELECT doctor_id FROM slots WHERE id = :s").param("s", slotId).query(UUID::class.java).optional().orElseThrow { NotFoundException("slot") }
            if (slotDoctor != toId) throw ConflictException("slot-wrong-doctor")
            appointments.reassign(req.appointmentId, slotId, me)
            reassigned = true
        }
        val status = if (reassigned) "COMPLETED" else "APPROVED"
        jdbc.sql("UPDATE referrals SET status = :s, to_doctor_id = :t, decided_by = :by, decided_at = now(), decision_note = :n WHERE id = :id")
            .param("s", status).param("t", toId).param("by", me.id).param("n", req.decisionNote?.trim()?.ifBlank { null }).param("id", id).update()
        AuditDetails.put("toDoctorId", toId.toString())
        AuditDetails.put("status", status)
        for (d in listOf(r.fromId, toId)) inbox.notify(d, r.branchId, "REFERRAL_APPROVED", "referral-approved", emptyMap(), mapOf("referralId" to id.toString()))
        return get(id)
    }

    @Transactional
    @Audited(action = "REFERRAL_REJECTED", entityType = "REFERRAL", entityId = "#p0")
    fun reject(id: UUID, req: RejectReferralRequest): ReferralResponse {
        val me = current.user()
        val r = lock(id, me.branchId)
        if (r.status != "PROPOSED") throw ConflictException("invalid-referral-state")
        jdbc.sql("UPDATE referrals SET status = 'REJECTED', decided_by = :by, decided_at = now(), decision_note = :n WHERE id = :id")
            .param("by", me.id).param("n", req.decisionNote!!.trim()).param("id", id).update()
        inbox.notify(r.fromId, r.branchId, "REFERRAL_REJECTED", "referral-rejected", emptyMap(), mapOf("referralId" to id.toString()))
        return get(id)
    }

    @Transactional(readOnly = true)
    fun list(status: String?, pageable: Pageable): PageResponse<ReferralResponse> {
        val me = current.user()
        val params = mutableMapOf<String, Any?>("b" to me.branchId, "me" to me.id)
        val from = StringBuilder("$FROM WHERE r.branch_id = :b")
        if (me.role == Role.DOCTOR) from.append(" AND (r.from_doctor_id = :me OR r.to_doctor_id = :me)") else if (me.role != Role.MANAGER) forbidden()
        if (status != null) { from.append(" AND r.status = :st"); params["st"] = status }
        return jdbc.page(COLS, from.toString(), params, "r.created_at DESC, r.id", pageable, mapper)
    }

    private fun get(id: UUID) = jdbc.sql("SELECT $COLS FROM $FROM WHERE r.id = :id").param("id", id).query(mapper).single()

    private fun lock(id: UUID, branchId: UUID): ReferralRow =
        jdbc.sql("SELECT id, branch_id, patient_id, from_doctor_id, to_doctor_id, to_specialty_id, status FROM referrals WHERE id = :id AND branch_id = :b FOR UPDATE")
            .param("id", id).param("b", branchId)
            .query { rs, _ -> ReferralRow(rs.uuid("id")!!, rs.uuid("branch_id")!!, rs.uuid("patient_id")!!, rs.uuid("from_doctor_id")!!, rs.uuid("to_doctor_id"), rs.shortOrNull("to_specialty_id"), rs.getString("status")) }
            .optional().orElseThrow { NotFoundException("referral") }

    private fun requireDoctor(doctorId: UUID, branchId: UUID, excluding: UUID) {
        val ok = jdbc.sql("SELECT EXISTS (SELECT 1 FROM users WHERE id = :d AND branch_id = :b AND role = 'DOCTOR' AND status = 'VERIFIED' AND deleted_at IS NULL)")
            .param("d", doctorId).param("b", branchId).query(Boolean::class.javaObjectType).single()
        if (!ok || doctorId == excluding) throw ConflictException("invalid-referral-target")
    }

    private companion object {
        const val COLS = "r.id, r.patient_id, r.from_doctor_id, r.to_doctor_id, r.to_specialty_id, r.reason, r.status, r.decision_note, r.decided_at, r.created_at, " +
            "p.first_name AS pf, p.last_name AS pl, f.first_name AS ff, f.last_name AS fl, t.first_name AS tf, t.last_name AS tl"
        const val FROM = "referrals r JOIN users p ON p.id = r.patient_id JOIN users f ON f.id = r.from_doctor_id LEFT JOIN users t ON t.id = r.to_doctor_id"
    }
}

// ---------------------------------------------------------------------------------------------- stats

data class DoctorStats(
    val doctorId: UUID, val sessionsCompleted: Int, val patientsTreated: Int, val upcomingAppointments: Int,
    val averageRating: BigDecimal?, val ratingsCount: Int,
)

/** Personal numbers for a doctor: sessions delivered, patients, upcoming load and average rating. Never reads the private skill insights. */
@Service
class DoctorStatsService(private val jdbc: JdbcClient, private val current: CurrentUserService) {
    @Transactional(readOnly = true)
    fun mine(): DoctorStats = compute(current.user().id!!)

    @Transactional(readOnly = true)
    fun of(doctorId: UUID): DoctorStats {
        current.user()
        val doctor = current.inMyBranch(doctorId)
        if (doctor.role != Role.DOCTOR) throw NotFoundException("doctor")
        return compute(doctorId)
    }

    private fun compute(doctorId: UUID): DoctorStats = jdbc.sql(
        """SELECT (SELECT count(*) FROM treatment_sessions WHERE doctor_id = :d AND ended_at IS NOT NULL) AS sessions,
                  (SELECT count(DISTINCT patient_id) FROM treatment_sessions WHERE doctor_id = :d) AS patients,
                  (SELECT count(*) FROM appointments a JOIN slots s ON s.id = a.slot_id
                    WHERE a.doctor_id = :d AND a.status IN ('BOOKED','CONFIRMED','UNCONFIRMED') AND s.starts_at > now()) AS upcoming,
                  (SELECT avg(rating) FROM session_feedback WHERE doctor_id = :d) AS avg_rating,
                  (SELECT count(*) FROM session_feedback WHERE doctor_id = :d) AS ratings""",
    ).param("d", doctorId).query { rs, _ ->
        DoctorStats(doctorId, rs.getInt("sessions"), rs.getInt("patients"), rs.getInt("upcoming"), rs.getBigDecimal("avg_rating")?.setScale(2, RoundingMode.HALF_UP), rs.getInt("ratings"))
    }.single()
}
