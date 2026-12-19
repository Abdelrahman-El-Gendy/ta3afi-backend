package com.ta3afi.booking

import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.persistence.date
import com.ta3afi.common.persistence.db
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.shortOrNull
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import jakarta.validation.constraints.AssertTrue
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

data class WaitRequest(
    val doctorId: UUID? = null,
    val specialtyId: Short? = null,
    val preferredFrom: LocalDate? = null,
    val preferredTo: LocalDate? = null,
) {
    @get:com.fasterxml.jackson.annotation.JsonIgnore
    @get:AssertTrue(message = "doctorId or specialtyId is required")
    val hasTarget: Boolean get() = doctorId != null || specialtyId != null
}

data class WaitResponse(
    val id: UUID, val patientId: UUID, val doctorId: UUID?, val specialtyId: Short?, val preferredFrom: LocalDate?, val preferredTo: LocalDate?,
    val status: String, val offeredSlotId: UUID?, val offerExpiresAt: Instant?, val createdAt: Instant?,
)

/**
 * Offers a freed slot to the first waiting patient (oldest request that fits doctor or specialty and the date
 * window). The slot stays OPEN but is held for that patient until the offer expires: booking refuses it for others.
 */
@Service
class SlotOfferService(
    private val jdbc: JdbcClient,
    private val props: AppProperties,
    private val clock: BranchClock,
    private val notifier: BookingNotifier,
) {
    @Transactional
    fun offerFreedSlot(slotId: UUID): Boolean {
        val slot = jdbc.sql("SELECT id, branch_id, doctor_id, starts_at, ends_at, status FROM slots WHERE id = :id FOR UPDATE").param("id", slotId)
            .query { rs, _ -> arrayOf<Any>(rs.uuid("branch_id")!!, rs.uuid("doctor_id")!!, rs.instant("starts_at")!!, rs.instant("ends_at")!!, rs.getString("status")) }
            .optional().orElse(null) ?: return false
        val branchId = slot[0] as UUID
        val doctorId = slot[1] as UUID
        val starts = slot[2] as Instant
        val ends = slot[3] as Instant
        if (slot[4] != "OPEN" || !starts.isAfter(Instant.now())) return false
        val alreadyHeld = jdbc.sql("SELECT EXISTS (SELECT 1 FROM waiting_list WHERE offered_slot_id = :s AND status = 'OFFERED' AND offer_expires_at > now())")
            .param("s", slotId).query(Boolean::class.javaObjectType).single()
        if (alreadyHeld) return false
        val day = starts.atZone(clock.zone(branchId)).toLocalDate()
        val candidate = jdbc.sql(
            """SELECT w.id, w.patient_id FROM waiting_list w
               JOIN users u ON u.id = w.patient_id AND u.status = 'VERIFIED' AND u.deleted_at IS NULL
               WHERE w.status = 'WAITING' AND w.branch_id = :b
                 AND (w.doctor_id = :d OR (w.doctor_id IS NULL AND w.specialty_id IN (SELECT specialty_id FROM doctor_specialties WHERE doctor_id = :d)))
                 AND (w.preferred_from IS NULL OR w.preferred_from <= :day) AND (w.preferred_to IS NULL OR w.preferred_to >= :day)
                 AND NOT EXISTS (SELECT 1 FROM appointments a JOIN slots s2 ON s2.id = a.slot_id
                                 WHERE a.patient_id = w.patient_id AND a.status NOT IN ($NOT_LIVE) AND tstzrange(s2.starts_at, s2.ends_at) && tstzrange(:st, :en))
               ORDER BY w.created_at LIMIT 1 FOR UPDATE OF w SKIP LOCKED""",
        ).param("b", branchId).param("d", doctorId).param("day", day).param("st", starts.db()).param("en", ends.db())
            .query { rs, _ -> rs.uuid("id")!! to rs.uuid("patient_id")!! }.optional().orElse(null) ?: return false
        val minutes = props.booking.waitlistOfferMinutes
        val expires = Instant.now().plusSeconds(minutes * 60)
        jdbc.sql("UPDATE waiting_list SET status = 'OFFERED', offered_slot_id = :s, offered_at = now(), offer_expires_at = :e WHERE id = :id")
            .param("s", slotId).param("e", expires.db()).param("id", candidate.first).update()
        notifier.waitlistOffer(candidate.second, branchId, candidate.first, slotId, starts, minutes)
        return true
    }

    /** Job: offers that were not accepted in time expire, and the slot goes to the next waiting patient. */
    @Transactional
    fun expireOffers(): Int {
        val expired = jdbc.sql("UPDATE waiting_list SET status = 'EXPIRED' WHERE status = 'OFFERED' AND offer_expires_at <= now() RETURNING patient_id, branch_id, offered_slot_id")
            .query { rs, _ -> Triple(rs.uuid("patient_id")!!, rs.uuid("branch_id")!!, rs.uuid("offered_slot_id")) }.list()
        for ((patient, branch, slot) in expired) {
            notifier.waitlistExpired(patient, branch)
            if (slot != null) offerFreedSlot(slot)
        }
        return expired.size
    }
}

@Service
class WaitingListService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val appointments: AppointmentService,
    private val offers: SlotOfferService,
) {
    private val mapper = RowMapper<WaitResponse> { rs, _ ->
        WaitResponse(
            rs.uuid("id")!!, rs.uuid("patient_id")!!, rs.uuid("doctor_id"), rs.shortOrNull("specialty_id"), rs.date("preferred_from"), rs.date("preferred_to"),
            rs.getString("status"), rs.uuid("offered_slot_id"), rs.instant("offer_expires_at"), rs.instant("created_at"),
        )
    }

    @Transactional
    fun join(req: WaitRequest): WaitResponse {
        val me = current.user()
        if (req.preferredFrom != null && req.preferredTo != null && req.preferredTo.isBefore(req.preferredFrom)) throw BadRequestException("invalid-range")
        req.doctorId?.let {
            val doctor = current.inMyBranch(it)
            if (doctor.role != Role.DOCTOR) throw NotFoundException("doctor")
        }
        req.specialtyId?.let {
            val ok = jdbc.sql("SELECT EXISTS (SELECT 1 FROM specialties WHERE id = :id AND is_active)").param("id", it).query(Boolean::class.javaObjectType).single()
            if (!ok) throw BadRequestException("invalid-specialty-id")
        }
        val open = jdbc.sql("SELECT count(*) FROM waiting_list WHERE patient_id = :p AND status IN ('WAITING','OFFERED')").param("p", me.id).query(Long::class.javaObjectType).single()
        if (open >= MAX_OPEN) throw ConflictException("waiting-list-full")
        val id = jdbc.sql(
            """INSERT INTO waiting_list (branch_id, patient_id, doctor_id, specialty_id, preferred_from, preferred_to) VALUES (:b, :p, :d, :s, :f, :t) RETURNING id""",
        ).param("b", me.branchId).param("p", me.id).param("d", req.doctorId).param("s", req.specialtyId).param("f", req.preferredFrom).param("t", req.preferredTo)
            .query(UUID::class.java).single()
        return get(id, me.id!!)
    }

    @Transactional(readOnly = true)
    fun list(pageable: Pageable): PageResponse<WaitResponse> {
        val me = current.user()
        val where = if (me.role == Role.PATIENT) "waiting_list WHERE patient_id = :me AND status IN ('WAITING','OFFERED')" else "waiting_list WHERE branch_id = :b AND status IN ('WAITING','OFFERED')"
        return jdbc.page("*", where, mapOf("me" to me.id, "b" to me.branchId), "created_at, id", pageable, mapper)
    }

    @Transactional
    fun cancel(id: UUID) {
        val me = current.user()
        val before = jdbc.sql("SELECT status, offered_slot_id FROM waiting_list WHERE id = :id AND patient_id = :p AND status IN ('WAITING','OFFERED') FOR UPDATE")
            .param("id", id).param("p", me.id).query { rs, _ -> rs.getString("status") to rs.uuid("offered_slot_id") }.optional()
            .orElseThrow { NotFoundException("waiting list entry") }
        jdbc.sql("UPDATE waiting_list SET status = 'CANCELLED' WHERE id = :id").param("id", id).update()
        // Leaving while holding an offer releases the slot to the next waiting patient.
        if (before.first == "OFFERED" && before.second != null) offers.offerFreedSlot(before.second!!)
    }

    /** The patient takes the offered slot. This is a normal server-confirmed booking, so every booking rule still applies. */
    @Transactional
    fun accept(id: UUID): AppointmentResponse {
        val me = current.user()
        val offered = jdbc.sql("SELECT offered_slot_id, status, offer_expires_at FROM waiting_list WHERE id = :id AND patient_id = :p FOR UPDATE")
            .param("id", id).param("p", me.id).query { rs, _ -> Triple(rs.uuid("offered_slot_id"), rs.getString("status"), rs.instant("offer_expires_at")) }
            .optional().orElseThrow { NotFoundException("waiting list entry") }
        if (offered.second != "OFFERED" || offered.first == null) throw ConflictException("no-open-offer")
        if (offered.third == null || !offered.third!!.isAfter(Instant.now())) throw ConflictException("offer-expired")
        val appointmentId = appointments.book(BookCommand(me.id!!, offered.first!!, null, null, emptyList(), "PATIENT_DIRECT", me.id!!))
        return appointments.view(appointmentId, me, withCondition = true)
    }

    /** Declining removes the patient from the list; the slot goes to the next one. */
    @Transactional
    fun decline(id: UUID) {
        val me = current.user()
        val slot = jdbc.sql("UPDATE waiting_list SET status = 'CANCELLED' WHERE id = :id AND patient_id = :p AND status = 'OFFERED' RETURNING offered_slot_id")
            .param("id", id).param("p", me.id).query { rs, _ -> rs.uuid("offered_slot_id") }.optional().orElseThrow { NotFoundException("waiting list entry") }
        if (slot != null) offers.offerFreedSlot(slot)
    }

    private fun get(id: UUID, patientId: UUID): WaitResponse =
        jdbc.sql("SELECT * FROM waiting_list WHERE id = :id AND patient_id = :p").param("id", id).param("p", patientId).query(mapper).single()

    private companion object { const val MAX_OPEN = 5 }
}
