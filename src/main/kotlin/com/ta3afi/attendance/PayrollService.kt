package com.ta3afi.attendance

import com.ta3afi.common.audit.AuditDetails
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.persistence.date
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Digits
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

data class CompensationRequest(
    @field:DecimalMin("0") @field:Digits(integer = 8, fraction = 2) val lateRatePerMinute: BigDecimal? = null,
    @field:DecimalMin("0") @field:Digits(integer = 10, fraction = 2) val monthlySalary: BigDecimal? = null,
    @field:NotNull val effectiveFrom: LocalDate?,
)

data class CompensationResponse(val id: UUID, val lateRatePerMinute: BigDecimal?, val monthlySalary: BigDecimal?, val effectiveFrom: LocalDate, val effectiveTo: LocalDate?)

data class DecisionRequest(@field:Size(max = 500) val note: String? = null)

data class PenaltyResponse(
    val id: UUID, val userId: UUID, val firstName: String, val lastName: String, val workDate: LocalDate,
    val lateMinutes: Int, val rateApplied: BigDecimal, val amount: BigDecimal, val status: String, val note: String?,
)

/** Money about staff: the manager only. */
@Service
class PayrollService(private val jdbc: JdbcClient, private val current: CurrentUserService) {

    @Transactional
    @Audited(action = "COMPENSATION_SET", entityType = "USER", entityId = "#p0")
    fun setCompensation(userId: UUID, req: CompensationRequest) {
        val me = current.user()
        val staff = current.inMyBranch(userId)
        if (staff.role != Role.DOCTOR && staff.role != Role.ASSISTANT) throw NotFoundException("user")
        val from = req.effectiveFrom!!
        jdbc.sql("UPDATE staff_compensation SET effective_to = :f WHERE user_id = :u AND effective_to IS NULL AND effective_from < :f")
            .param("f", from).param("u", userId).update()
        try {
            jdbc.sql("INSERT INTO staff_compensation (user_id, late_rate_per_minute, monthly_salary, effective_from, created_by) VALUES (:u, :r, :s, :f, :by)")
                .param("u", userId).param("r", req.lateRatePerMinute).param("s", req.monthlySalary).param("f", from).param("by", me.id).update()
        } catch (e: DataIntegrityViolationException) {
            throw ConflictException("compensation-overlap")
        }
        // The figures stay out of the audit log; the history table keeps them.
        AuditDetails.put("effectiveFrom", from.toString())
    }

    @Transactional(readOnly = true)
    fun compensation(userId: UUID, pageable: Pageable): PageResponse<CompensationResponse> {
        current.inMyBranch(userId)
        return jdbc.page("id, late_rate_per_minute, monthly_salary, effective_from, effective_to", "staff_compensation WHERE user_id = :u", mapOf("u" to userId), "effective_from DESC", pageable) { rs, _ ->
            CompensationResponse(rs.uuid("id")!!, rs.getBigDecimal("late_rate_per_minute"), rs.getBigDecimal("monthly_salary"), rs.date("effective_from")!!, rs.date("effective_to"))
        }
    }

    @Transactional(readOnly = true)
    fun penalties(status: String?, pageable: Pageable): PageResponse<PenaltyResponse> {
        val me = current.user()
        val params = mutableMapOf<String, Any?>("b" to me.branchId)
        var from = "$FROM WHERE p.branch_id = :b"
        if (status != null) { from += " AND p.status = :s"; params["s"] = status }
        return jdbc.page(COLS, from, params, "r.work_date DESC, p.id", pageable, mapper)
    }

    @Transactional
    @Audited(action = "PENALTY_DECIDED", entityType = "LATENESS_PENALTY", entityId = "#p0")
    fun decide(id: UUID, status: String, note: String?): PenaltyResponse {
        val me = current.user()
        val updated = jdbc.sql(
            "UPDATE lateness_penalties SET status = :s, decided_by = :by, decided_at = now(), decision_note = :n WHERE id = :id AND branch_id = :b AND status = 'PROPOSED'",
        ).param("s", status).param("by", me.id).param("n", note?.trim()?.ifBlank { null }).param("id", id).param("b", me.branchId).update()
        val row = jdbc.sql("SELECT $COLS FROM $FROM WHERE p.id = :id AND p.branch_id = :b").param("id", id).param("b", me.branchId)
            .query(mapper).optional().orElseThrow { NotFoundException("penalty") }
        if (updated == 0) throw ConflictException("penalty-already-decided")
        AuditDetails.put("decision", status)
        return row
    }

    private val mapper = RowMapper<PenaltyResponse> { rs, _ ->
        PenaltyResponse(
            rs.uuid("id")!!, rs.uuid("user_id")!!, rs.getString("first_name"), rs.getString("last_name"), rs.date("work_date")!!,
            rs.getInt("late_minutes"), rs.getBigDecimal("rate_applied"), rs.getBigDecimal("amount"), rs.getString("status"), rs.getString("decision_note"),
        )
    }

    private companion object {
        const val COLS = "p.id, p.user_id, u.first_name, u.last_name, r.work_date, p.late_minutes, p.rate_applied, p.amount, p.status, p.decision_note"
        const val FROM = "lateness_penalties p JOIN users u ON u.id = p.user_id JOIN attendance_records r ON r.id = p.attendance_id"
    }
}
