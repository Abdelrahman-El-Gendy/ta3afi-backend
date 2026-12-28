package com.ta3afi.dashboard

import com.ta3afi.booking.BranchClock
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.persistence.db
import com.ta3afi.common.persistence.uuid
import com.ta3afi.users.CurrentUserService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

data class Dashboard(
    val date: LocalDate, val patientsToday: Int, val doctorsPresent: Int, val cancellationsToday: Int, val openComplaints: Int,
    val revenueToday: BigDecimal, val pendingLeave: Int, val proposedPenalties: Int, val reassignmentQueue: Int,
)

data class DoctorReport(val doctorId: UUID, val firstName: String, val lastName: String, val completedSessions: Int, val averageRating: BigDecimal?, val lateMinutes: Int)

data class Report(
    val from: LocalDate, val to: LocalDate, val revenueByMethod: Map<String, BigDecimal>,
    val appointmentsByStatus: Map<String, Int>, val doctors: List<DoctorReport>,
)

@Service
class DashboardService(private val jdbc: JdbcClient, private val current: CurrentUserService, private val clock: BranchClock) {

    @Transactional(readOnly = true)
    fun today(): Dashboard {
        val branch = current.user().branchId
        val date = clock.today(branch)
        val (from, to) = clock.dayRange(branch, date)
        fun count(sql: String) = jdbc.sql(sql).param("b", branch).param("f", from.db()).param("t", to.db()).param("d", date)
            .query(Int::class.javaObjectType).single()
        return Dashboard(
            date,
            count("SELECT count(DISTINCT a.patient_id) FROM appointments a JOIN slots s ON s.id = a.slot_id WHERE a.branch_id = :b AND s.starts_at >= :f AND s.starts_at < :t AND a.status NOT IN ('CANCELLED','REASSIGN_NEEDED')"),
            count("SELECT count(*) FROM attendance_records r JOIN users u ON u.id = r.user_id WHERE r.branch_id = :b AND u.role = 'DOCTOR' AND r.work_date = :d AND r.check_in_at IS NOT NULL AND r.check_out_at IS NULL"),
            count("SELECT count(*) FROM appointments WHERE branch_id = :b AND cancelled_at >= :f AND cancelled_at < :t"),
            count("SELECT count(*) FROM complaints WHERE branch_id = :b AND status <> 'RESOLVED'"),
            revenue(branch, date, date).values.fold(BigDecimal.ZERO, BigDecimal::add),
            count("SELECT count(*) FROM leave_requests WHERE branch_id = :b AND status = 'PENDING'"),
            count("SELECT count(*) FROM lateness_penalties WHERE branch_id = :b AND status = 'PROPOSED'"),
            count("SELECT count(*) FROM appointments WHERE branch_id = :b AND status = 'REASSIGN_NEEDED'"),
        )
    }

    @Transactional(readOnly = true)
    fun report(from: LocalDate, to: LocalDate): Report {
        val branch = current.user().branchId
        if (to.isBefore(from) || to.isAfter(from.plusDays(366))) throw BadRequestException("invalid-range")
        val start = clock.dayRange(branch, from).first
        val end = clock.dayRange(branch, to).second
        val byStatus = jdbc.sql(
            "SELECT a.status, count(*) AS n FROM appointments a JOIN slots s ON s.id = a.slot_id WHERE a.branch_id = :b AND s.starts_at >= :f AND s.starts_at < :t GROUP BY a.status",
        ).param("b", branch).param("f", start.db()).param("t", end.db()).query { rs, _ -> rs.getString("status") to rs.getInt("n") }.list().toMap()
        val doctors = jdbc.sql(
            """SELECT u.id, u.first_name, u.last_name,
                 (SELECT count(*) FROM appointments a JOIN slots s ON s.id = a.slot_id WHERE a.doctor_id = u.id AND a.status = 'COMPLETED' AND s.starts_at >= :f AND s.starts_at < :t) AS sessions,
                 (SELECT round(avg(rating), 2) FROM session_feedback x WHERE x.doctor_id = u.id AND x.created_at >= :f AND x.created_at < :t) AS rating,
                 (SELECT COALESCE(sum(late_minutes), 0) FROM attendance_records r WHERE r.user_id = u.id AND r.work_date BETWEEN :from AND :to) AS late
               FROM users u WHERE u.branch_id = :b AND u.role = 'DOCTOR' AND u.deleted_at IS NULL ORDER BY u.first_name, u.id""",
        ).param("b", branch).param("f", start.db()).param("t", end.db()).param("from", from).param("to", to)
            .query { rs, _ -> DoctorReport(rs.uuid("id")!!, rs.getString("first_name"), rs.getString("last_name"), rs.getInt("sessions"), rs.getBigDecimal("rating"), rs.getInt("late")) }.list()
        return Report(from, to, revenue(branch, from, to), byStatus, doctors)
    }

    /** Money received minus refunds, by the branch-local day it moved. */
    private fun revenue(branch: UUID, from: LocalDate, to: LocalDate): Map<String, BigDecimal> =
        jdbc.sql(
            """SELECT method, sum(CASE WHEN kind = 'REFUND' THEN -amount ELSE amount END) AS total FROM payments
               WHERE branch_id = :b AND status = 'SUCCEEDED' AND paid_at >= :f AND paid_at < :t GROUP BY method""",
        ).param("b", branch).param("f", clock.dayRange(branch, from).first.db()).param("t", clock.dayRange(branch, to).second.db())
            .query { rs, _ -> rs.getString("method") to rs.getBigDecimal("total") }.list().toMap()
}

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Dashboard")
class DashboardController(private val service: DashboardService) {

    @GetMapping("/dashboard")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Today at a glance")
    fun dashboard() = service.today()

    @GetMapping("/reports")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Revenue, appointments and doctors over at most a year")
    fun report(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) from: LocalDate,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) to: LocalDate,
    ) = service.report(from, to)
}
