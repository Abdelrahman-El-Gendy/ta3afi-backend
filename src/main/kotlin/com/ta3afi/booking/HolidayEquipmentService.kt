package com.ta3afi.booking

import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.persistence.date
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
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
import java.time.LocalDate
import java.util.UUID

data class HolidayRequest(@field:NotNull val date: LocalDate?, @field:NotBlank @field:Size(max = 120) val name: String)

data class HolidayResponse(val id: UUID, val date: LocalDate, val name: String, val closedSlots: Int = 0)

/** Branch-wide closed days. Creating one closes the day's slots at once, so booking is closed automatically. */
@Service
class HolidayService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val slots: SlotService,
    private val clock: BranchClock,
) {
    private val mapper = RowMapper<HolidayResponse> { rs, _ -> HolidayResponse(rs.uuid("id")!!, rs.date("holiday_date")!!, rs.getString("name")) }

    @Transactional
    @Audited(action = "HOLIDAY_CREATED", entityType = "BRANCH_HOLIDAY", entityId = "#result.id")
    fun create(req: HolidayRequest): HolidayResponse {
        val me = current.user()
        val date = req.date!!
        if (date.isBefore(clock.today(me.branchId))) throw BadRequestException("holiday-in-past")
        val id = try {
            jdbc.sql("INSERT INTO branch_holidays (branch_id, holiday_date, name, created_by) VALUES (:b, :d, :n, :by) RETURNING id")
                .param("b", me.branchId).param("d", date).param("n", req.name.trim()).param("by", me.id).query(UUID::class.java).single()
        } catch (e: DuplicateKeyException) {
            throw ConflictException("holiday-exists")
        }
        val (from, to) = clock.dayRange(me.branchId, date)
        val closed = slots.closeRange(me.branchId, null, from, to, "HOLIDAY")
        return HolidayResponse(id, date, req.name.trim(), closed)
    }

    @Transactional
    @Audited(action = "HOLIDAY_DELETED", entityType = "BRANCH_HOLIDAY", entityId = "#p0")
    fun delete(id: UUID) {
        val me = current.user()
        val holiday = jdbc.sql("SELECT id, holiday_date, name FROM branch_holidays WHERE id = :id AND branch_id = :b AND deleted_at IS NULL")
            .param("id", id).param("b", me.branchId).query(mapper).optional().orElseThrow { NotFoundException("holiday") }
        jdbc.sql("UPDATE branch_holidays SET deleted_at = now() WHERE id = :id").param("id", id).update()
        val (from, to) = clock.dayRange(me.branchId, holiday.date)
        slots.reopenRange(me.branchId, from, to, "HOLIDAY")
    }

    @Transactional(readOnly = true)
    fun list(from: LocalDate?, pageable: Pageable): PageResponse<HolidayResponse> {
        val me = current.user()
        val start = from ?: clock.today(me.branchId)
        return jdbc.page("id, holiday_date, name", "branch_holidays WHERE branch_id = :b AND deleted_at IS NULL AND holiday_date >= :f", mapOf("b" to me.branchId, "f" to start), "holiday_date", pageable, mapper)
    }
}

data class EquipmentRequest(
    @field:NotBlank @field:Size(max = 120) val name: String,
    @field:Size(max = 500) val description: String? = null,
    @field:Min(0) val totalCount: Int = 1,
    @field:Pattern(regexp = "AVAILABLE|MAINTENANCE|BROKEN") val status: String = "AVAILABLE",
)

data class EquipmentResponse(val id: UUID, val name: String, val description: String?, val totalCount: Int, val status: String)

/** Devices as their own entity. Booking checks status and count inside its transaction (design rule 4). */
@Service
class EquipmentService(private val jdbc: JdbcClient, private val current: CurrentUserService) {
    private val mapper = RowMapper<EquipmentResponse> { rs, _ ->
        EquipmentResponse(rs.uuid("id")!!, rs.getString("name"), rs.getString("description"), rs.getInt("total_count"), rs.getString("status"))
    }

    @Transactional
    @Audited(action = "EQUIPMENT_CREATED", entityType = "EQUIPMENT", entityId = "#result.id")
    fun create(req: EquipmentRequest): EquipmentResponse {
        val me = current.user()
        try {
            val id = jdbc.sql("INSERT INTO equipment (branch_id, name, description, total_count, status, created_by) VALUES (:b, :n, :d, :c, :s, :by) RETURNING id")
                .param("b", me.branchId).param("n", req.name.trim()).param("d", req.description).param("c", req.totalCount).param("s", req.status).param("by", me.id)
                .query(UUID::class.java).single()
            return get(id, me.branchId)
        } catch (e: DuplicateKeyException) {
            throw ConflictException("equipment-name-taken")
        }
    }

    @Transactional
    @Audited(action = "EQUIPMENT_UPDATED", entityType = "EQUIPMENT", entityId = "#p0")
    fun update(id: UUID, req: EquipmentRequest): EquipmentResponse {
        val me = current.user()
        val before = get(id, me.branchId)
        try {
            jdbc.sql("UPDATE equipment SET name = :n, description = :d, total_count = :c, status = :s WHERE id = :id")
                .param("n", req.name.trim()).param("d", req.description).param("c", req.totalCount).param("s", req.status).param("id", id).update()
        } catch (e: DuplicateKeyException) {
            throw ConflictException("equipment-name-taken")
        }
        com.ta3afi.common.audit.AuditDetails.put("fromStatus", before.status)
        com.ta3afi.common.audit.AuditDetails.put("toStatus", req.status)
        com.ta3afi.common.audit.AuditDetails.put("fromCount", before.totalCount)
        com.ta3afi.common.audit.AuditDetails.put("toCount", req.totalCount)
        return get(id, me.branchId)
    }

    @Transactional
    @Audited(action = "EQUIPMENT_DELETED", entityType = "EQUIPMENT", entityId = "#p0")
    fun delete(id: UUID) {
        val me = current.user()
        get(id, me.branchId)
        val inUse = jdbc.sql(
            """SELECT EXISTS (SELECT 1 FROM appointment_equipment ae JOIN appointments a ON a.id = ae.appointment_id JOIN slots s ON s.id = a.slot_id
               WHERE ae.equipment_id = :id AND a.status NOT IN ($NOT_LIVE) AND s.starts_at > now())""",
        ).param("id", id).query(Boolean::class.javaObjectType).single()
        if (inUse) throw ConflictException("equipment-in-use")
        jdbc.sql("UPDATE equipment SET deleted_at = now() WHERE id = :id").param("id", id).update()
    }

    @Transactional(readOnly = true)
    fun list(pageable: Pageable): PageResponse<EquipmentResponse> {
        val me = current.user()
        return jdbc.page("id, name, description, total_count, status", "equipment WHERE branch_id = :b AND deleted_at IS NULL", mapOf("b" to me.branchId), "lower(name)", pageable, mapper)
    }

    private fun get(id: UUID, branchId: UUID): EquipmentResponse =
        jdbc.sql("SELECT id, name, description, total_count, status FROM equipment WHERE id = :id AND branch_id = :b AND deleted_at IS NULL")
            .param("id", id).param("b", branchId).query(mapper).optional().orElseThrow { NotFoundException("equipment") }
}
