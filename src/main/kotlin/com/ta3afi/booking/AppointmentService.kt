package com.ta3afi.booking

import com.ta3afi.common.audit.Audited
import com.ta3afi.common.audit.SensitiveAccess
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.persistence.db
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.shortOrNull
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.User
import com.ta3afi.users.UserRepository
import com.ta3afi.users.UserStatus
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** Published inside the cancelling transaction, so payment and manager follow-ups commit or roll back with it. */
data class AppointmentCancelled(val appointmentId: UUID, val branchId: UUID, val patientId: UUID, val cancelledBy: UUID, val startsAt: Instant?, val previousStatus: String)

data class BookCommand(
    val patientId: UUID,
    val slotId: UUID,
    val condition: String?,
    val specialtyId: Short?,
    val equipment: List<EquipmentNeed>,
    val via: String,
    val bookedBy: UUID,
    val idempotencyKey: UUID? = null,
)

private data class SlotLock(val id: UUID, val branchId: UUID, val doctorId: UUID, val startsAt: Instant, val endsAt: Instant, val status: String)

private data class ApptLock(val id: UUID, val patientId: UUID, val doctorId: UUID, val branchId: UUID, val slotId: UUID?, val status: String)

private data class AppRow(
    val id: UUID, val branchId: UUID, val patientId: UUID, val doctorId: UUID, val specialtyId: Short?, val status: String, val bookedVia: String,
    val condition: String?, val price: BigDecimal, val amountPaid: BigDecimal, val paymentStatus: String, val confirmedAt: Instant?, val arrivedAt: Instant?, val cancelledAt: Instant?,
    val createdAt: Instant?, val updatedAt: Instant?, val version: Long, val startsAt: Instant?, val endsAt: Instant?,
    val patientFirst: String, val patientLast: String, val doctorFirst: String, val doctorLast: String,
)

/**
 * Booking is confirmed by the server only. Conflict protection has two layers: the slot row is locked and its
 * status checked inside the transaction, and the partial unique index `uq_appointments_live_slot` is the backstop
 * that makes a double booking impossible even if this code were wrong.
 */
@Service
class AppointmentService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val users: UserRepository,
    private val events: AppointmentEvents,
    private val offers: SlotOfferService,
    private val notifier: BookingNotifier,
    private val clock: BranchClock,
    private val sensitive: SensitiveAccess,
    private val publisher: ApplicationEventPublisher,
) {
    // ---------------------------------------------------------------- booking

    @Transactional
    fun bookAsPatient(req: BookRequest, idempotencyKey: UUID?): AppointmentResponse {
        val me = current.user()
        val id = book(
            BookCommand(me.id!!, req.slotId!!, req.conditionDescription, req.specialtyId, req.equipment,
                if (req.fromSuggestion) "PATIENT_AI_SUGGESTION" else "PATIENT_DIRECT", me.id!!, idempotencyKey),
        )
        return view(id, me, withCondition = true)
    }

    @Transactional
    @Audited(action = "APPOINTMENT_BOOKED_BY_MANAGER", entityType = "APPOINTMENT", entityId = "#result.id")
    fun bookAsManager(req: ManagerBookRequest): AppointmentResponse {
        val me = current.user()
        val patient = current.inMyBranch(req.patientId!!)
        refuseSelfAssignment(me, req.slotId!!)
        val id = book(BookCommand(patient.id!!, req.slotId!!, req.conditionDescription, req.specialtyId, req.equipment, "MANAGER", me.id!!))
        return view(id, me, shape = actorShape(me))
    }

    /**
     * A doctor holding APPOINTMENT_ASSIGN must not put a patient into their own slot: a booked appointment makes them
     * that patient's "treating doctor" (design rule 9) and would open the patient's medical data to them.
     */
    private fun refuseSelfAssignment(actor: User, slotId: UUID) {
        if (actor.role != Role.DOCTOR) return
        val own = jdbc.sql("SELECT EXISTS (SELECT 1 FROM slots WHERE id = :s AND doctor_id = :d)").param("s", slotId).param("d", actor.id)
            .query(Boolean::class.javaObjectType).single()
        if (own) forbidden()
    }

    /** The shared booking transaction. Callers have already authorised the actor; the patient must be a live patient of the slot's branch. */
    @Transactional
    fun book(cmd: BookCommand): UUID {
        val patient = users.findByIdAndDeletedAtIsNull(cmd.patientId)?.takeIf { it.role == Role.PATIENT && it.status == UserStatus.VERIFIED }
            ?: throw ConflictException("invalid-patient")
        cmd.idempotencyKey?.let { existingByKey(patient.id!!, it)?.let { id -> return id } }
        lockPatient(patient.id!!) // serialises this patient's bookings, so two overlapping slots cannot both pass the busy check

        val slot = lockSlots(listOf(cmd.slotId)).firstOrNull() ?: throw NotFoundException("slot")
        if (slot.branchId != patient.branchId) throw NotFoundException("slot")
        // A concurrent retry with the same key waited for the slot lock above: answer with what it created.
        cmd.idempotencyKey?.let { existingByKey(patient.id!!, it)?.let { id -> return id } }

        requireBookable(slot, patient.id!!, excludeAppointment = null)
        cmd.specialtyId?.let {
            val ok = jdbc.sql("SELECT EXISTS (SELECT 1 FROM specialties WHERE id = :id AND is_active)").param("id", it).query(Boolean::class.javaObjectType).single()
            if (!ok) throw BadRequestException("invalid-specialty-id")
        }
        val needs = reserveEquipment(slot.branchId, cmd.equipment, slot, excludeAppointment = null)

        val id = try {
            jdbc.sql(
                """INSERT INTO appointments (branch_id, patient_id, doctor_id, slot_id, specialty_id, status, booked_via, booked_by,
                       condition_description, idempotency_key, created_by)
                   VALUES (:b, :p, :d, :s, :sp, 'BOOKED', :via, :by, :cond, :key, :by) RETURNING id""",
            ).param("b", slot.branchId).param("p", patient.id).param("d", slot.doctorId).param("s", slot.id).param("sp", cmd.specialtyId)
                .param("via", cmd.via).param("by", cmd.bookedBy).param("cond", cmd.condition?.trim()?.ifBlank { null }).param("key", cmd.idempotencyKey)
                .query(UUID::class.java).single()
        } catch (e: DuplicateKeyException) {
            // uq_appointments_live_slot: someone else holds the slot (the lock above makes this a never-expected backstop).
            throw ConflictException("slot-not-available")
        }
        jdbc.sql("UPDATE slots SET status = 'BOOKED' WHERE id = :id").param("id", slot.id).update()
        for ((equipmentId, qty) in needs) {
            jdbc.sql("INSERT INTO appointment_equipment (appointment_id, equipment_id, quantity) VALUES (:a, :e, :q)")
                .param("a", id).param("e", equipmentId).param("q", qty).update()
        }
        // An accepted waiting-list offer is now fulfilled.
        jdbc.sql("UPDATE waiting_list SET status = 'BOOKED' WHERE patient_id = :p AND offered_slot_id = :s AND status = 'OFFERED'")
            .param("p", patient.id).param("s", slot.id).update()
        events.record(id, "BOOKED", null, "BOOKED", cmd.bookedBy, mapOf("via" to cmd.via, "slotId" to slot.id.toString()))

        notifier.bookedForDoctor(slot.doctorId, slot.branchId, id, slot.startsAt, patient.fullName)
        if (cmd.bookedBy != patient.id) notifier.bookedForPatient(patient.id!!, slot.branchId, id, slot.startsAt)
        return id
    }

    // NO KEY UPDATE serialises this patient's bookings without conflicting with the key-share locks that foreign-key inserts
    // (notifications, events, audit) take on the same row.
    private fun lockPatient(patientId: UUID) {
        jdbc.sql("SELECT 1 FROM users WHERE id = :p FOR NO KEY UPDATE").param("p", patientId).query(Int::class.javaObjectType).list()
    }

    private fun existingByKey(patientId: UUID, key: UUID): UUID? =
        jdbc.sql("SELECT id FROM appointments WHERE patient_id = :p AND idempotency_key = :k").param("p", patientId).param("k", key)
            .query(UUID::class.java).optional().orElse(null)

    /** Locks the slot rows in id order (a fixed order cannot deadlock). */
    private fun lockSlots(ids: List<UUID>): List<SlotLock> =
        jdbc.sql("SELECT id, branch_id, doctor_id, starts_at, ends_at, status FROM slots WHERE id IN (:ids) ORDER BY id FOR UPDATE")
            .param("ids", ids.distinct())
            .query { rs, _ -> SlotLock(rs.uuid("id")!!, rs.uuid("branch_id")!!, rs.uuid("doctor_id")!!, rs.instant("starts_at")!!, rs.instant("ends_at")!!, rs.getString("status")) }
            .list()

    private fun requireBookable(slot: SlotLock, patientId: UUID, excludeAppointment: UUID?) {
        if (slot.status != "OPEN") throw ConflictException("slot-not-available")
        if (!slot.startsAt.isAfter(Instant.now())) throw ConflictException("slot-in-past")
        val doctorLive = jdbc.sql("SELECT EXISTS (SELECT 1 FROM users WHERE id = :d AND role = 'DOCTOR' AND status = 'VERIFIED' AND deleted_at IS NULL)")
            .param("d", slot.doctorId).query(Boolean::class.javaObjectType).single()
        if (!doctorLive) throw ConflictException("slot-not-available")
        val held = jdbc.sql("SELECT EXISTS (SELECT 1 FROM waiting_list WHERE offered_slot_id = :s AND status = 'OFFERED' AND offer_expires_at > now() AND patient_id <> :p)")
            .param("s", slot.id).param("p", patientId).query(Boolean::class.javaObjectType).single()
        if (held) throw ConflictException("slot-held")
        val closedDay = jdbc.sql("SELECT EXISTS (SELECT 1 FROM branch_holidays WHERE branch_id = :b AND deleted_at IS NULL AND holiday_date = :d)")
            .param("b", slot.branchId).param("d", slot.startsAt.atZone(clock.zone(slot.branchId)).toLocalDate()).query(Boolean::class.javaObjectType).single()
        if (closedDay) throw ConflictException("branch-closed")
        val sql = StringBuilder(
            "SELECT EXISTS (SELECT 1 FROM appointments a JOIN slots s ON s.id = a.slot_id WHERE a.patient_id = :p AND a.status NOT IN ($NOT_LIVE) " +
                "AND tstzrange(s.starts_at, s.ends_at) && tstzrange(:st, :en)",
        )
        if (excludeAppointment != null) sql.append(" AND a.id <> :x")
        sql.append(")")
        var q = jdbc.sql(sql.toString()).param("p", patientId).param("st", slot.startsAt.db()).param("en", slot.endsAt.db())
        if (excludeAppointment != null) q = q.param("x", excludeAppointment)
        if (q.query(Boolean::class.javaObjectType).single()) throw ConflictException("patient-busy")
    }

    /**
     * Design rule 4: status must be AVAILABLE and the sum of overlapping reserved quantities must stay within total_count.
     * The equipment rows are locked (in id order) so two bookings for the last device cannot both pass.
     */
    private fun reserveEquipment(branchId: UUID, needs: List<EquipmentNeed>, slot: SlotLock, excludeAppointment: UUID?): Map<UUID, Int> {
        val merged = needs.groupBy { it.equipmentId!! }.mapValues { (_, v) -> v.sumOf { it.quantity } }.toSortedMap()
        for ((equipmentId, qty) in merged) {
            val row = jdbc.sql("SELECT total_count, status FROM equipment WHERE id = :id AND branch_id = :b AND deleted_at IS NULL FOR UPDATE")
                .param("id", equipmentId).param("b", branchId).query { rs, _ -> rs.getInt("total_count") to rs.getString("status") }.optional()
                .orElseThrow { NotFoundException("equipment") }
            if (row.second != "AVAILABLE") throw ConflictException("equipment-unavailable")
            val sql = StringBuilder(
                "SELECT COALESCE(SUM(ae.quantity), 0) FROM appointment_equipment ae JOIN appointments a ON a.id = ae.appointment_id JOIN slots s ON s.id = a.slot_id " +
                    "WHERE ae.equipment_id = :e AND a.status NOT IN ($NOT_LIVE) AND tstzrange(s.starts_at, s.ends_at) && tstzrange(:st, :en)",
            )
            if (excludeAppointment != null) sql.append(" AND a.id <> :x")
            var q = jdbc.sql(sql.toString()).param("e", equipmentId).param("st", slot.startsAt.db()).param("en", slot.endsAt.db())
            if (excludeAppointment != null) q = q.param("x", excludeAppointment)
            val used = q.query(Long::class.javaObjectType).single()
            if (used + qty > row.first) throw ConflictException("equipment-busy")
        }
        return merged
    }

    // ---------------------------------------------------------------- change

    @Transactional
    fun cancel(id: UUID, reason: String?): AppointmentResponse {
        val me = current.user()
        val a = lockAppointment(id, me, ownOnly = me.role == Role.PATIENT)
        if (a.status !in CHANGEABLE) throw ConflictException("invalid-appointment-state")
        jdbc.sql("UPDATE appointments SET status = 'CANCELLED', cancelled_at = clock_timestamp(), cancelled_by = :by, cancel_reason = :r, version = version + 1 WHERE id = :id")
            .param("by", me.id).param("r", reason?.trim()?.ifBlank { null }).param("id", id).update()
        events.record(id, "CANCELLED", a.status, "CANCELLED", me.id, mapOf("by" to me.role.name))
        val startsAt = a.slotId?.let { slotStart(it) }
        // Cancelling frees the slot at once, but only if this appointment really held it (not a REASSIGN_NEEDED leftover).
        if (a.slotId != null && a.status in NOT_STARTED) {
            val freed = jdbc.sql("UPDATE slots SET status = 'OPEN' WHERE id = :s AND status = 'BOOKED'").param("s", a.slotId).update()
            if (freed == 1) offers.offerFreedSlot(a.slotId)
        }
        if (me.id != a.patientId) notifier.cancelled(a.patientId, a.branchId, id, startsAt)
        notifier.cancelled(a.doctorId, a.branchId, id, startsAt)
        publisher.publishEvent(AppointmentCancelled(id, a.branchId, a.patientId, me.id!!, startsAt, a.status))
        return view(id, me, shape = actorShape(me))
    }

    @Transactional
    fun confirm(id: UUID): AppointmentResponse {
        val me = current.user()
        val a = lockAppointment(id, me, ownOnly = true)
        if (a.status != "BOOKED" && a.status != "UNCONFIRMED") throw ConflictException("invalid-appointment-state")
        if (a.slotId == null || !slotStart(a.slotId)!!.isAfter(Instant.now())) throw ConflictException("slot-in-past")
        jdbc.sql("UPDATE appointments SET status = 'CONFIRMED', confirmed_at = now(), version = version + 1 WHERE id = :id").param("id", id).update()
        events.record(id, "CONFIRMED", a.status, "CONFIRMED", me.id)
        return view(id, me, withCondition = true)
    }

    @Transactional
    @Audited(action = "APPOINTMENT_ASSIGNED", entityType = "APPOINTMENT", entityId = "#result.id")
    fun assign(id: UUID, slotId: UUID): AppointmentResponse {
        val me = current.user()
        refuseSelfAssignment(me, slotId)
        reassign(id, slotId, me)
        return view(id, me, shape = actorShape(me))
    }

    /** Moves a live (or REASSIGN_NEEDED) appointment to another slot, possibly of another doctor. The caller has authorised [actor]. */
    @Transactional
    fun reassign(id: UUID, newSlotId: UUID, actor: User) {
        val a = lockAppointment(id, actor, ownOnly = false)
        if (a.status !in CHANGEABLE) throw ConflictException("invalid-appointment-state")
        if (a.slotId == newSlotId) throw BadRequestException("same-slot")
        lockPatient(a.patientId)
        val locked = lockSlots(listOfNotNull(a.slotId, newSlotId))
        val target = locked.firstOrNull { it.id == newSlotId } ?: throw NotFoundException("slot")
        if (target.branchId != a.branchId) throw NotFoundException("slot")
        requireBookable(target, a.patientId, excludeAppointment = id)
        val needs = jdbc.sql("SELECT equipment_id, quantity FROM appointment_equipment WHERE appointment_id = :a").param("a", id)
            .query { rs, _ -> EquipmentNeed(rs.uuid("equipment_id"), rs.getInt("quantity")) }.list()
        reserveEquipment(a.branchId, needs, target, excludeAppointment = id)

        val freedOld = a.slotId != null && a.status in NOT_STARTED
        if (freedOld) jdbc.sql("UPDATE slots SET status = 'OPEN' WHERE id = :s AND status = 'BOOKED'").param("s", a.slotId).update()
        jdbc.sql("UPDATE slots SET status = 'BOOKED' WHERE id = :s").param("s", newSlotId).update()
        try {
            jdbc.sql(
                """UPDATE appointments SET doctor_id = :d, slot_id = :s, status = 'BOOKED', confirmed_at = NULL, reminder_count = 0,
                   last_reminder_at = NULL, version = version + 1 WHERE id = :id""",
            ).param("d", target.doctorId).param("s", newSlotId).param("id", id).update()
        } catch (e: DuplicateKeyException) {
            throw ConflictException("slot-not-available")
        }
        events.record(
            id, if (a.status == "REASSIGN_NEEDED") "REASSIGNED" else "MOVED", a.status, "BOOKED", actor.id,
            mapOf("fromDoctor" to a.doctorId.toString(), "toDoctor" to target.doctorId.toString(), "toSlot" to newSlotId.toString()),
        )
        notifier.reassigned(a.patientId, a.branchId, id, target.startsAt)
        notifier.reassigned(target.doctorId, a.branchId, id, target.startsAt)
        if (target.doctorId != a.doctorId) notifier.cancelled(a.doctorId, a.branchId, id, null)
        if (freedOld) offers.offerFreedSlot(a.slotId!!)
    }

    private fun lockAppointment(id: UUID, me: User, ownOnly: Boolean): ApptLock {
        val sql = StringBuilder("SELECT id, patient_id, doctor_id, branch_id, slot_id, status FROM appointments WHERE id = :id AND branch_id = :b")
        if (ownOnly) sql.append(" AND patient_id = :me")
        sql.append(" FOR UPDATE")
        var q = jdbc.sql(sql.toString()).param("id", id).param("b", me.branchId)
        if (ownOnly) q = q.param("me", me.id)
        return q.query { rs, _ -> ApptLock(rs.uuid("id")!!, rs.uuid("patient_id")!!, rs.uuid("doctor_id")!!, rs.uuid("branch_id")!!, rs.uuid("slot_id"), rs.getString("status")) }
            .optional().orElseThrow { NotFoundException("appointment") }
    }

    private fun slotStart(slotId: UUID): Instant? =
        jdbc.sql("SELECT starts_at FROM slots WHERE id = :id").param("id", slotId).query { rs, _ -> rs.instant("starts_at") }.optional().orElse(null)

    // ---------------------------------------------------------------- reads

    /** Not read-only: a doctor reading the condition text writes a sensitive-access row. */
    @Transactional
    fun get(id: UUID): AppointmentResponse {
        val me = current.user()
        val r = view(id, me, withCondition = me.role == Role.PATIENT || me.role == Role.DOCTOR)
        if (me.role == Role.DOCTOR && r.conditionDescription != null) sensitive.record(r.patientId!!, "APPOINTMENT_CONDITION", id.toString())
        return r
    }

    @Transactional(readOnly = true)
    fun list(status: String?, doctorId: UUID?, from: Instant?, to: Instant?, updatedSince: Instant?, pageable: Pageable): PageResponse<AppointmentResponse> {
        val me = current.user()
        val params = mutableMapOf<String, Any?>("branch" to me.branchId, "me" to me.id)
        val where = StringBuilder("$BASE WHERE a.branch_id = :branch AND ${scope(me.role)}")
        if (status != null) { where.append(" AND a.status = :status"); params["status"] = status }
        if (doctorId != null) { where.append(" AND a.doctor_id = :doctor"); params["doctor"] = doctorId }
        if (from != null) { where.append(" AND s.starts_at >= :from"); params["from"] = from.db() }
        if (to != null) { where.append(" AND s.starts_at < :to"); params["to"] = to.db() }
        if (updatedSince != null) { where.append(" AND a.updated_at > :since"); params["since"] = updatedSince.db() }
        val order = if (from != null) "s.starts_at ASC NULLS LAST, a.id" else "COALESCE(s.starts_at, a.created_at) DESC, a.id"
        val page = jdbc.page(COLS, where.toString(), params, order, pageable, rowMapper)
        val equipment = equipmentFor(page.items.map { it.id })
        return PageResponse(page.items.map { toResponse(it, me.role, equipment[it.id].orEmpty(), withCondition = false) }, page.page, page.size, page.totalElements, page.totalPages)
    }

    /** Loads one appointment inside the caller's scope (404 outside it) and shapes it for the caller's role. */
    fun view(id: UUID, me: User, withCondition: Boolean = false, shape: Role = me.role): AppointmentResponse {
        val row = jdbc.sql("SELECT $COLS FROM $BASE WHERE a.id = :id AND a.branch_id = :branch AND ${scope(shape)}")
            .params(mapOf("id" to id, "branch" to me.branchId, "me" to me.id))
            .query(rowMapper).optional().orElseThrow { NotFoundException("appointment") }
        return toResponse(row, shape, equipmentFor(listOf(id))[id].orEmpty(), withCondition)
    }

    /** What a booking action returns: a manager-level view for anyone acting with assigning authority (manager or granted user), the patient's own for a patient. */
    private fun actorShape(me: User) = if (me.role == Role.PATIENT) Role.PATIENT else Role.MANAGER

    private fun scope(role: Role) = when (role) {
        Role.PATIENT -> "a.patient_id = :me"
        Role.DOCTOR -> "a.doctor_id = :me"
        Role.MANAGER -> "TRUE"
        // The assistant's schedule is the appointments of the doctor they work for.
        Role.ASSISTANT -> "a.doctor_id IN (SELECT da.doctor_id FROM doctor_assistants da WHERE da.assistant_id = :me AND da.unassigned_at IS NULL)"
    }

    private fun equipmentFor(ids: List<UUID>): Map<UUID, List<EquipmentUse>> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc.sql("SELECT ae.appointment_id, e.id, e.name, ae.quantity FROM appointment_equipment ae JOIN equipment e ON e.id = ae.equipment_id WHERE ae.appointment_id IN (:ids) ORDER BY e.name")
            .param("ids", ids).query { rs, _ -> rs.uuid("appointment_id")!! to EquipmentUse(rs.uuid("id")!!, rs.getString("name"), rs.getInt("quantity")) }
            .list().groupBy({ it.first }, { it.second })
    }

    private fun toResponse(r: AppRow, role: Role, equipment: List<EquipmentUse>, withCondition: Boolean): AppointmentResponse {
        val staff = role != Role.PATIENT
        return AppointmentResponse(
            id = r.id, status = r.status, bookedVia = r.bookedVia,
            doctor = PersonRef(r.doctorId, r.doctorFirst, r.doctorLast),
            patient = if (staff) PersonRef(r.patientId, r.patientFirst, r.patientLast) else null,
            patientId = r.patientId.takeIf { staff || role == Role.PATIENT },
            startsAt = r.startsAt, endsAt = r.endsAt, equipment = equipment, specialtyId = r.specialtyId,
            // The condition text is the patient's own words about their health: patient and treating doctor only.
            conditionDescription = r.condition.takeIf { withCondition && (role == Role.PATIENT || role == Role.DOCTOR) },
            price = r.price.takeIf { role == Role.PATIENT || role == Role.MANAGER },
            paymentStatus = r.paymentStatus.takeIf { role == Role.PATIENT || role == Role.MANAGER },
            amountPaid = r.amountPaid.takeIf { role == Role.PATIENT || role == Role.MANAGER },
            // The assistant takes cash, so sees what is still owed and nothing else about the money.
            amountDue = (r.price - r.amountPaid).max(BigDecimal.ZERO).takeIf { role == Role.ASSISTANT && r.status != "CANCELLED" && r.status != "NO_SHOW" && r.price.signum() > 0 },
            confirmedAt = r.confirmedAt, arrivedAt = r.arrivedAt, cancelledAt = r.cancelledAt,
            createdAt = r.createdAt, updatedAt = r.updatedAt, version = r.version,
        )
    }

    private val rowMapper = RowMapper<AppRow> { rs, _ ->
        AppRow(
            rs.uuid("id")!!, rs.uuid("branch_id")!!, rs.uuid("patient_id")!!, rs.uuid("doctor_id")!!, rs.shortOrNull("specialty_id"),
            rs.getString("status"), rs.getString("booked_via"), rs.getString("condition_description"), rs.getBigDecimal("price"),
            rs.getBigDecimal("amount_paid"), rs.getString("payment_status"), rs.instant("confirmed_at"), rs.instant("arrived_at"), rs.instant("cancelled_at"),
            rs.instant("created_at"), rs.instant("updated_at"), rs.getLong("version"), rs.instant("starts_at"), rs.instant("ends_at"),
            rs.getString("pf"), rs.getString("pl"), rs.getString("df"), rs.getString("dl"),
        )
    }

    private companion object {
        const val COLS = "a.id, a.branch_id, a.patient_id, a.doctor_id, a.specialty_id, a.status, a.booked_via, a.condition_description, a.price, a.amount_paid, a.payment_status, " +
            "a.confirmed_at, a.arrived_at, a.cancelled_at, a.created_at, a.updated_at, a.version, s.starts_at, s.ends_at, " +
            "p.first_name AS pf, p.last_name AS pl, d.first_name AS df, d.last_name AS dl"
        const val BASE = "appointments a LEFT JOIN slots s ON s.id = a.slot_id JOIN users p ON p.id = a.patient_id JOIN users d ON d.id = a.doctor_id"
    }
}
