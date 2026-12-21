package com.ta3afi.booking

import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.shortOrNull
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.qr.QrService
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.data.domain.Pageable
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import com.ta3afi.common.error.ApiException
import java.time.Instant
import java.util.UUID

data class ArrivalRequest(@field:NotBlank @field:Size(max = 200) val token: String)

/** What the scanner needs at the desk: who, with which doctor, when, which device. Nothing medical. */
data class ArrivalResponse(
    val appointmentId: UUID,
    val status: String,
    val patient: PersonRef,
    val doctor: PersonRef,
    val startsAt: Instant,
    val endsAt: Instant,
    val equipment: List<EquipmentUse>,
    val alreadyArrived: Boolean,
)

/**
 * The assistant (or a manager, or anyone with PATIENT_CHECKIN) scans a patient's QR: the backend resolves the token,
 * finds the patient's appointment of today and records the arrival with server time.
 */
@Service
class ArrivalService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val qr: QrService,
    private val events: AppointmentEvents,
    private val notifier: BookingNotifier,
    private val clock: BranchClock,
) {
    @Transactional
    fun recordArrival(token: String): ArrivalResponse {
        val scanner = current.user()
        val identity = qr.resolve(token) // 404 for an unknown, expired or other-branch token
        if (identity.role != Role.PATIENT) throw NotFoundException("qr")
        val (dayStart, dayEnd) = clock.dayRange(scanner.branchId, clock.today(scanner.branchId))
        val row = jdbc.sql(
            """SELECT a.id, a.status, a.doctor_id, s.starts_at, s.ends_at, d.first_name AS df, d.last_name AS dl
               FROM appointments a JOIN slots s ON s.id = a.slot_id JOIN users d ON d.id = a.doctor_id
               WHERE a.patient_id = :p AND a.branch_id = :b AND a.status IN ('BOOKED','CONFIRMED','UNCONFIRMED','ARRIVED')
                 AND s.starts_at >= :ds AND s.starts_at < :de
               ORDER BY (a.status = 'ARRIVED') DESC, s.starts_at LIMIT 1 FOR UPDATE OF a""",
        ).param("p", identity.userId).param("b", scanner.branchId)
            .param("ds", dayStart.atOffset(java.time.ZoneOffset.UTC)).param("de", dayEnd.atOffset(java.time.ZoneOffset.UTC))
            .query { rs, _ ->
                ArrivalRow(rs.uuid("id")!!, rs.getString("status"), rs.uuid("doctor_id")!!, rs.instant("starts_at")!!, rs.instant("ends_at")!!, rs.getString("df"), rs.getString("dl"))
            }.optional().orElseThrow { ApiException(HttpStatus.NOT_FOUND, "no-appointment-today") }
        val already = row.status == "ARRIVED"
        if (!already) {
            jdbc.sql("UPDATE appointments SET status = 'ARRIVED', arrived_at = now(), arrival_recorded_by = :by, version = version + 1 WHERE id = :id")
                .param("by", scanner.id).param("id", row.id).update()
            events.record(row.id, "ARRIVED", row.status, "ARRIVED", scanner.id)
            notifier.patientArrived(row.doctorId, scanner.branchId, row.id, "${identity.firstName} ${identity.lastName}".trim())
        }
        val equipment = jdbc.sql("SELECT e.id, e.name, ae.quantity FROM appointment_equipment ae JOIN equipment e ON e.id = ae.equipment_id WHERE ae.appointment_id = :a ORDER BY e.name")
            .param("a", row.id).query { rs, _ -> EquipmentUse(rs.uuid("id")!!, rs.getString("name"), rs.getInt("quantity")) }.list()
        return ArrivalResponse(
            row.id, "ARRIVED", PersonRef(identity.userId, identity.firstName, identity.lastName), PersonRef(row.doctorId, row.doctorFirst, row.doctorLast),
            row.startsAt, row.endsAt, equipment, already,
        )
    }

    private data class ArrivalRow(val id: UUID, val status: String, val doctorId: UUID, val startsAt: Instant, val endsAt: Instant, val doctorFirst: String, val doctorLast: String)
}

data class SpecialtyRef(val id: Short, val code: String, val nameEn: String, val nameAr: String, val primary: Boolean)

data class DoctorSummary(val id: UUID, val firstName: String, val lastName: String, val seniority: String, val specialties: List<SpecialtyRef>)

/** Who a patient can book with. No contact data. */
@Service
class DoctorDirectoryService(private val jdbc: JdbcClient, private val current: CurrentUserService) {
    @Transactional(readOnly = true)
    fun list(specialtyId: Short?, pageable: Pageable): PageResponse<DoctorSummary> {
        val me = current.user()
        val params = mutableMapOf<String, Any?>("b" to me.branchId)
        val from = StringBuilder("users u JOIN staff_profiles sp ON sp.user_id = u.id WHERE u.branch_id = :b AND u.role = 'DOCTOR' AND u.status = 'VERIFIED' AND u.deleted_at IS NULL")
        if (specialtyId != null) {
            from.append(" AND EXISTS (SELECT 1 FROM doctor_specialties ds WHERE ds.doctor_id = u.id AND ds.specialty_id = :sp)")
            params["sp"] = specialtyId
        }
        val mapper = RowMapper<Triple<UUID, Pair<String, String>, String>> { rs, _ -> Triple(rs.uuid("id")!!, rs.getString("first_name") to rs.getString("last_name"), rs.getString("seniority")) }
        val page = jdbc.page("u.id, u.first_name, u.last_name, sp.seniority", from.toString(), params, "u.first_name, u.last_name, u.id", pageable, mapper)
        val specialties = if (page.items.isEmpty()) emptyMap() else jdbc.sql(
            "SELECT ds.doctor_id, s.id, s.code, s.name_en, s.name_ar, ds.is_primary FROM doctor_specialties ds JOIN specialties s ON s.id = ds.specialty_id WHERE ds.doctor_id IN (:ids) ORDER BY ds.is_primary DESC, s.code",
        ).param("ids", page.items.map { it.first }).query { rs, _ ->
            rs.uuid("doctor_id")!! to SpecialtyRef(rs.shortOrNull("id")!!, rs.getString("code"), rs.getString("name_en"), rs.getString("name_ar"), rs.getBoolean("is_primary"))
        }.list().groupBy({ it.first }, { it.second })
        return PageResponse(
            page.items.map { DoctorSummary(it.first, it.second.first, it.second.second, it.third, specialties[it.first].orEmpty()) },
            page.page, page.size, page.totalElements, page.totalPages,
        )
    }
}
