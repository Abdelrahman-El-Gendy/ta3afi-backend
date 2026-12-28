package com.ta3afi.sessions

import com.fasterxml.jackson.annotation.JsonInclude
import com.ta3afi.booking.BranchClock
import com.ta3afi.booking.PersonRef
import com.ta3afi.booking.forbidden
import com.ta3afi.common.audit.SensitiveRead
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.common.persistence.date
import com.ta3afi.common.persistence.db
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.shortOrNull
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.User
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.roundToInt

data class StepInput(
    @field:NotNull @field:Pattern(regexp = "EXERCISE|SESSION|FOLLOW_UP|OTHER") val stepType: String?,
    @field:NotBlank @field:Size(max = 200) val title: String?,
    @field:Size(max = 4000) val instructions: String? = null,
    /** Exercise video in object storage. Only https links are accepted. */
    @field:Pattern(regexp = "^https://\\S{1,1000}$") val mediaUrl: String? = null,
    @field:Min(1) @field:Max(1000) val sets: Int? = null,
    @field:Min(1) @field:Max(1000) val reps: Int? = null,
    @field:Min(1) @field:Max(21) val frequencyPerWeek: Int? = null,
    val dueDate: LocalDate? = null,
)

data class CreatePlanRequest(
    @field:NotNull val patientId: UUID?,
    @field:NotBlank @field:Size(max = 200) val title: String?,
    val startDate: LocalDate? = null,
    val endDate: LocalDate? = null,
    @field:Min(1) @field:Max(1000) val plannedSessions: Int? = null,
    @field:Size(max = 4000) val patientInstructions: String? = null,
    @field:Valid @field:Size(max = 100) val steps: List<StepInput> = emptyList(),
)

data class UpdatePlanRequest(
    @field:Size(min = 1, max = 200) val title: String? = null,
    @field:Pattern(regexp = "ACTIVE|COMPLETED|CANCELLED") val status: String? = null,
    val endDate: LocalDate? = null,
    @field:Min(1) @field:Max(1000) val plannedSessions: Int? = null,
    @field:Size(max = 4000) val patientInstructions: String? = null,
)

data class CompletionRequest(@field:NotNull val clientUuid: UUID?, val completedAt: Instant? = null, @field:Size(max = 500) val note: String? = null)

data class CompletionResponse(val id: UUID, val stepId: UUID, val completedAt: Instant, val note: String?, val clientUuid: UUID)

data class StepResponse(
    val id: UUID, val position: Int, val stepType: String, val title: String, val instructions: String?, val mediaUrl: String?,
    val sets: Int?, val reps: Int?, val frequencyPerWeek: Int?, val dueDate: LocalDate?, val completions: Int,
)

/** Patient and doctor see the whole plan; a manager gets the header and the adherence only (steps and instructions need a complaint). */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class PlanResponse(
    val id: UUID, val patientId: UUID, val patient: PersonRef?, val doctor: PersonRef, val title: String, val status: String,
    val startDate: LocalDate, val endDate: LocalDate?, val plannedSessions: Int?, val completedSessions: Int,
    val patientInstructions: String?, val steps: List<StepResponse>?, val adherencePercent: Int?, val complaintOnFile: Boolean?,
)

data class StepProgress(val stepId: UUID, val title: String, val expected: Int, val completed: Int, val overdue: Boolean)

data class AdherenceResponse(val planId: UUID, val adherencePercent: Int?, val overdueSteps: Int, val steps: List<StepProgress>)

/**
 * Adherence = completed / expected, as a percentage, over the steps that were due by [today].
 * - a step with `frequency_per_week` expects `ceil(frequency * days since the plan started / 7)` completions
 *   (the days are counted up to the plan's end date once it has passed);
 * - a step with only a due date expects one completion once the due date is reached;
 * - a step with neither is not scheduled and expects nothing.
 * Completions beyond the expectation never push a step over 100 %. No expectation yet means no percentage (null).
 */
object AdherenceCalculator {
    fun expected(frequencyPerWeek: Int?, dueDate: LocalDate?, planStart: LocalDate, planEnd: LocalDate?, today: LocalDate): Int {
        if (frequencyPerWeek != null) {
            val last = if (planEnd != null && planEnd.isBefore(today)) planEnd else today
            val days = ChronoUnit.DAYS.between(planStart, last) + 1
            return if (days <= 0) 0 else ceil(frequencyPerWeek * days / 7.0).toInt()
        }
        if (dueDate != null && !dueDate.isAfter(today)) return 1
        return 0
    }

    fun percent(steps: List<StepProgress>): Int? {
        val expected = steps.sumOf { it.expected }
        if (expected == 0) return null
        val done = steps.sumOf { minOf(it.completed, it.expected) }
        return (done * 100.0 / expected).roundToInt()
    }
}

private data class PlanRow(
    val id: UUID, val branchId: UUID, val patientId: UUID, val doctorId: UUID, val title: String, val status: String, val startDate: LocalDate,
    val endDate: LocalDate?, val plannedSessions: Int?, val instructions: String?, val pf: String, val pl: String, val df: String, val dl: String,
)

@Service
class AdherenceService(private val jdbc: JdbcClient) {
    fun compute(planId: UUID, planStart: LocalDate, planEnd: LocalDate?, today: LocalDate): AdherenceResponse {
        val steps = jdbc.sql(
            """SELECT st.id, st.title, st.frequency_per_week, st.due_date,
                      (SELECT count(*) FROM step_completions c WHERE c.step_id = st.id) AS done
               FROM treatment_plan_steps st WHERE st.plan_id = :p AND st.deleted_at IS NULL ORDER BY st.position""",
        ).param("p", planId).query { rs, _ ->
            val due = rs.date("due_date")
            val done = rs.getInt("done")
            StepProgress(
                rs.uuid("id")!!, rs.getString("title"),
                AdherenceCalculator.expected(rs.shortOrNull("frequency_per_week")?.toInt(), due, planStart, planEnd, today), done,
                overdue = rs.shortOrNull("frequency_per_week") == null && due != null && due.isBefore(today) && done == 0,
            )
        }.list()
        return AdherenceResponse(planId, AdherenceCalculator.percent(steps), steps.count { it.overdue }, steps)
    }
}

@Service
class PlanService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val treating: TreatingDoctors,
    private val adherence: AdherenceService,
    private val clock: BranchClock,
) {
    private val mapper = RowMapper<PlanRow> { rs, _ ->
        PlanRow(
            rs.uuid("id")!!, rs.uuid("branch_id")!!, rs.uuid("patient_id")!!, rs.uuid("doctor_id")!!, rs.getString("title"), rs.getString("status"),
            rs.date("start_date")!!, rs.date("end_date"), rs.shortOrNull("planned_sessions")?.toInt(), rs.getString("patient_instructions"),
            rs.getString("pf"), rs.getString("pl"), rs.getString("df"), rs.getString("dl"),
        )
    }

    @Transactional
    @SensitiveRead(resource = "TREATMENT_PLAN", patient = "#result.patientId", resourceId = "#result.id")
    fun create(req: CreatePlanRequest): PlanResponse {
        val me = current.user()
        val patient = current.inMyBranch(req.patientId!!)
        if (patient.role != Role.PATIENT) throw NotFoundException("patient")
        treating.require(me.id!!, patient.id!!)
        val start = req.startDate ?: clock.today(me.branchId)
        if (req.endDate != null && req.endDate.isBefore(start)) throw BadRequestException("invalid-plan")
        val id = jdbc.sql(
            """INSERT INTO treatment_plans (branch_id, patient_id, doctor_id, title, start_date, end_date, planned_sessions, patient_instructions, created_by)
               VALUES (:b, :p, :d, :t, :s, :e, :n, :i, :d) RETURNING id""",
        ).param("b", me.branchId).param("p", patient.id).param("d", me.id).param("t", req.title!!.trim()).param("s", start).param("e", req.endDate)
            .param("n", req.plannedSessions).param("i", req.patientInstructions?.trim()?.ifBlank { null }).query(UUID::class.java).single()
        req.steps.forEachIndexed { i, s -> insertStep(id, i + 1, s) }
        return view(load(id), me)
    }

    @Transactional
    @SensitiveRead(resource = "TREATMENT_PLAN", patient = "#result.patientId", resourceId = "#result.id")
    fun update(id: UUID, req: UpdatePlanRequest): PlanResponse {
        val me = current.user()
        val p = loadOwn(id, me)
        val end = req.endDate ?: p.endDate
        if (end != null && end.isBefore(p.startDate)) throw BadRequestException("invalid-plan")
        jdbc.sql(
            "UPDATE treatment_plans SET title = COALESCE(:t, title), status = COALESCE(:s, status), end_date = :e, planned_sessions = COALESCE(:n, planned_sessions), patient_instructions = COALESCE(:i, patient_instructions) WHERE id = :id",
        ).param("t", req.title?.trim()).param("s", req.status).param("e", end).param("n", req.plannedSessions).param("i", req.patientInstructions?.trim()).param("id", id).update()
        return view(load(id), me)
    }

    @Transactional
    @SensitiveRead(resource = "TREATMENT_PLAN", patient = "#result.patientId", resourceId = "#result.id")
    fun addStep(planId: UUID, step: StepInput): PlanResponse {
        val me = current.user()
        loadOwn(planId, me)
        val next = jdbc.sql("SELECT COALESCE(max(position), 0) + 1 FROM treatment_plan_steps WHERE plan_id = :p").param("p", planId).query(Int::class.javaObjectType).single()
        insertStep(planId, next, step)
        return view(load(planId), me)
    }

    @Transactional
    @SensitiveRead(resource = "TREATMENT_PLAN", patient = "#result.patientId", resourceId = "#result.id")
    fun removeStep(planId: UUID, stepId: UUID): PlanResponse {
        val me = current.user()
        loadOwn(planId, me)
        val n = jdbc.sql("UPDATE treatment_plan_steps SET deleted_at = now() WHERE id = :s AND plan_id = :p AND deleted_at IS NULL").param("s", stepId).param("p", planId).update()
        if (n == 0) throw NotFoundException("step")
        return view(load(planId), me)
    }

    /** Not read-only: a staff read writes a sensitive-access row. */
    @Transactional
    @SensitiveRead(resource = "TREATMENT_PLAN", patient = "#result.patientId", resourceId = "#result.id")
    fun get(id: UUID): PlanResponse {
        val me = current.user()
        val p = load(id, me.branchId)
        when (me.role) {
            Role.PATIENT -> if (p.patientId != me.id) throw NotFoundException("plan")
            Role.DOCTOR -> if (p.doctorId != me.id) forbidden()
            Role.MANAGER -> Unit
            Role.ASSISTANT -> forbidden() // assistants never see medical content
        }
        return view(p, me)
    }

    @Transactional
    @SensitiveRead(resource = "TREATMENT_PLAN", patient = "#result.items.![patientId]")
    fun list(patientId: UUID?, pageable: Pageable): PageResponse<PlanResponse> {
        val me = current.user()
        val params = mutableMapOf<String, Any?>("b" to me.branchId, "me" to me.id)
        val from = StringBuilder("$FROM WHERE t.branch_id = :b")
        when (me.role) {
            Role.PATIENT -> from.append(" AND t.patient_id = :me")
            Role.DOCTOR -> from.append(" AND t.doctor_id = :me")
            Role.MANAGER -> Unit
            Role.ASSISTANT -> forbidden()
        }
        if (patientId != null && me.role != Role.PATIENT) { from.append(" AND t.patient_id = :pid"); params["pid"] = patientId }
        val page = jdbc.page(COLS, from.toString(), params, "t.created_at DESC, t.id", pageable, mapper)
        return PageResponse(page.items.map { view(it, me) }, page.page, page.size, page.totalElements, page.totalPages)
    }

    @Transactional
    @SensitiveRead(resource = "ADHERENCE", patient = "#result.patientId", resourceId = "#p0")
    fun adherence(planId: UUID): AdherenceView {
        val me = current.user()
        val p = load(planId, me.branchId)
        if (me.role == Role.PATIENT && p.patientId != me.id) throw NotFoundException("plan")
        if (me.role == Role.DOCTOR && p.doctorId != me.id) forbidden()
        if (me.role == Role.ASSISTANT) forbidden()
        return AdherenceView(p.patientId, adherence.compute(planId, p.startDate, p.endDate, clock.today(p.branchId)))
    }

    /** The patient records that they did a step. The client's UUID makes an offline retry return the first result instead of a duplicate. */
    @Transactional
    fun complete(stepId: UUID, req: CompletionRequest): CompletionResponse {
        val me = current.user()
        val step = jdbc.sql(
            """SELECT st.id, p.status, p.start_date FROM treatment_plan_steps st JOIN treatment_plans p ON p.id = st.plan_id
               WHERE st.id = :s AND st.deleted_at IS NULL AND p.patient_id = :me AND p.branch_id = :b""",
        ).param("s", stepId).param("me", me.id).param("b", me.branchId).query { rs, _ -> rs.getString("status") to rs.getDate("start_date").toLocalDate() }.optional().orElseThrow { NotFoundException("step") }
        if (step.first != "ACTIVE") throw ConflictException("plan-not-active")
        val at = req.completedAt ?: Instant.now()
        if (at.isAfter(Instant.now().plusSeconds(300))) throw BadRequestException("invalid-completion")
        if (at.isBefore(step.second.atStartOfDay(clock.zone(me.branchId)).toInstant())) throw BadRequestException("invalid-completion")
        jdbc.sql(
            """INSERT INTO step_completions (step_id, patient_id, completed_at, note, client_uuid) VALUES (:s, :p, :at, :n, :c)
               ON CONFLICT (client_uuid) DO NOTHING""",
        ).param("s", stepId).param("p", me.id).param("at", at.db()).param("n", req.note?.trim()?.ifBlank { null }).param("c", req.clientUuid).update()
        // A retry (same client UUID) finds the first row. A UUID that belongs to someone else's or another step's completion is refused.
        val row = jdbc.sql("SELECT id, step_id, patient_id, completed_at, note, client_uuid FROM step_completions WHERE client_uuid = :c").param("c", req.clientUuid)
            .query { rs, _ -> CompletionResponse(rs.uuid("id")!!, rs.uuid("step_id")!!, rs.instant("completed_at")!!, rs.getString("note"), rs.uuid("client_uuid")!!) to rs.uuid("patient_id") }.single()
        if (row.second != me.id || row.first.stepId != stepId) throw ConflictException("client-uuid-conflict")
        return row.first
    }

    private fun insertStep(planId: UUID, position: Int, s: StepInput) {
        jdbc.sql(
            """INSERT INTO treatment_plan_steps (plan_id, position, step_type, title, instructions, media_url, sets, reps, frequency_per_week, due_date)
               VALUES (:p, :pos, :t, :title, :i, :m, :sets, :reps, :f, :due)""",
        ).param("p", planId).param("pos", position).param("t", s.stepType).param("title", s.title!!.trim()).param("i", s.instructions?.trim()?.ifBlank { null })
            .param("m", s.mediaUrl).param("sets", s.sets).param("reps", s.reps).param("f", s.frequencyPerWeek).param("due", s.dueDate).update()
    }

    private fun view(p: PlanRow, me: User): PlanResponse {
        val manager = me.role == Role.MANAGER
        val complaint = if (manager) jdbc.sql("SELECT EXISTS (SELECT 1 FROM complaints WHERE patient_id = :p AND doctor_id = :d)").param("p", p.patientId).param("d", p.doctorId).query(Boolean::class.javaObjectType).single() else null
        val full = !manager || complaint == true
        val today = clock.today(p.branchId)
        val progress = adherence.compute(p.id, p.startDate, p.endDate, today)
        val steps = if (full) {
            val byId = progress.steps.associateBy { it.stepId }
            jdbc.sql("SELECT * FROM treatment_plan_steps WHERE plan_id = :p AND deleted_at IS NULL ORDER BY position").param("p", p.id).query { rs, _ ->
                val id = rs.uuid("id")!!
                StepResponse(
                    id, rs.getInt("position"), rs.getString("step_type"), rs.getString("title"), rs.getString("instructions"), rs.getString("media_url"),
                    rs.shortOrNull("sets")?.toInt(), rs.shortOrNull("reps")?.toInt(), rs.shortOrNull("frequency_per_week")?.toInt(), rs.date("due_date"),
                    byId[id]?.completed ?: 0,
                )
            }.list()
        } else null
        val sessions = jdbc.sql("SELECT count(*) FROM treatment_sessions WHERE patient_id = :p AND doctor_id = :d AND ended_at IS NOT NULL").param("p", p.patientId).param("d", p.doctorId).query(Int::class.javaObjectType).single()
        return PlanResponse(
            p.id, p.patientId, PersonRef(p.patientId, p.pf, p.pl).takeIf { me.role != Role.PATIENT }, PersonRef(p.doctorId, p.df, p.dl), p.title, p.status,
            p.startDate, p.endDate, p.plannedSessions, sessions,
            patientInstructions = p.instructions.takeIf { full }, steps = steps, adherencePercent = progress.adherencePercent, complaintOnFile = complaint,
        )
    }

    private fun loadOwn(id: UUID, me: User): PlanRow {
        val p = load(id, me.branchId)
        if (p.doctorId != me.id) forbidden()
        return p
    }

    private fun load(id: UUID, branchId: UUID): PlanRow =
        jdbc.sql("SELECT $COLS FROM $FROM WHERE t.id = :id AND t.branch_id = :b").param("id", id).param("b", branchId).query(mapper).optional().orElseThrow { NotFoundException("plan") }

    private fun load(id: UUID): PlanRow = jdbc.sql("SELECT $COLS FROM $FROM WHERE t.id = :id").param("id", id).query(mapper).single()

    private companion object {
        const val COLS = "t.id, t.branch_id, t.patient_id, t.doctor_id, t.title, t.status, t.start_date, t.end_date, t.planned_sessions, t.patient_instructions, " +
            "p.first_name AS pf, p.last_name AS pl, d.first_name AS df, d.last_name AS dl"
        const val FROM = "treatment_plans t JOIN users p ON p.id = t.patient_id JOIN users d ON d.id = t.doctor_id"
    }
}

data class AdherenceView(val patientId: UUID, val adherence: AdherenceResponse)

/** Daily job: tells patient and doctor when steps were missed or adherence is low. At most one reminder per plan every 20 hours. */
@Service
class AdherenceReminderService(private val jdbc: JdbcClient, private val adherence: AdherenceService, private val inbox: NotificationInbox, private val clock: BranchClock) {
    @Transactional
    fun run(): Int {
        val plans = jdbc.sql(
            """SELECT t.id, t.branch_id, t.patient_id, t.doctor_id, t.start_date, t.end_date, p.first_name || ' ' || p.last_name AS patient_name
               FROM treatment_plans t JOIN users p ON p.id = t.patient_id
               WHERE t.status = 'ACTIVE' AND p.status = 'VERIFIED' AND p.deleted_at IS NULL""",
        ).query { rs, _ ->
            arrayOf<Any?>(rs.uuid("id"), rs.uuid("branch_id"), rs.uuid("patient_id"), rs.uuid("doctor_id"), rs.date("start_date"), rs.date("end_date"), rs.getString("patient_name"))
        }.list()
        var sent = 0
        for (row in plans) {
            val planId = row[0] as UUID
            val branch = row[1] as UUID
            val patient = row[2] as UUID
            val doctor = row[3] as UUID
            val start = row[4] as LocalDate
            val today = clock.today(branch)
            val result = adherence.compute(planId, start, row[5] as LocalDate?, today)
            val low = result.adherencePercent != null && result.adherencePercent < LOW_PERCENT && ChronoUnit.DAYS.between(start, today) >= 7
            if (result.overdueSteps == 0 && !low) continue
            val recent = jdbc.sql(
                "SELECT EXISTS (SELECT 1 FROM notifications WHERE user_id = :u AND type = 'ADHERENCE_MISSED' AND data ->> 'planId' = :p AND created_at > now() - interval '20 hours')",
            ).param("u", patient).param("p", planId.toString()).query(Boolean::class.javaObjectType).single()
            if (recent) continue
            val percent = result.adherencePercent?.toString() ?: "-"
            val data = mapOf("planId" to planId.toString())
            inbox.notify(patient, branch, "ADHERENCE_MISSED", "adherence-missed-patient", mapOf("missed" to result.overdueSteps.toString(), "percent" to percent), data)
            inbox.notify(doctor, branch, "ADHERENCE_MISSED", "adherence-missed-doctor", mapOf("patient" to (row[6] as String), "percent" to percent), data)
            sent++
        }
        return sent
    }

    private companion object { const val LOW_PERCENT = 50 }
}

@Component
class SessionJobs(private val reminders: AdherenceReminderService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "0 0 8 * * *")
    @SchedulerLock(name = "adherenceReminders", lockAtMostFor = "PT20M", lockAtLeastFor = "PT1M")
    fun adherenceReminders() {
        val n = reminders.run()
        if (n > 0) log.info("Adherence reminders sent for {} plans", n)
    }
}
