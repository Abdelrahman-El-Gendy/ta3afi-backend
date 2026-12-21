package com.ta3afi.sessions

import com.ta3afi.booking.BranchClock
import com.ta3afi.common.error.ConflictException
import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.time.temporal.ChronoUnit
import com.ta3afi.assistants.AssistantLinkService
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** Phase 1-3 review findings, one failing test each before the fix. */
class ReviewFindingsTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures
    @Autowired lateinit var clock: BranchClock
    @Autowired lateinit var links: AssistantLinkService
    @Autowired lateinit var tx: TransactionTemplate

    private val api get() = fx.api
    private var hours = 400L

    @Test
    fun `a doctor cannot attach a metric to another doctor's plan for the same patient`() {
        val branch = api.newBranch()
        val owner = fx.doctor(branch)
        val other = fx.doctor(branch)
        val patient = api.user(branch, Role.PATIENT)
        val pt = api.login(patient.email)
        fx.book(pt, fx.slot(owner, hours++))
        fx.book(pt, fx.slot(other, hours++))
        val plan = api.post("/api/v1/plans", mapOf("patientId" to patient.id, "title" to "Rehab"), api.login(owner.email))
        assertEquals(201, plan.response.status, plan.response.contentAsString)
        val planId = api.body(plan).get("id").asString()

        val metric = mapOf("type" to "PAIN_LEVEL", "value" to 4, "planId" to planId)
        val refused = api.post("/api/v1/patients/${patient.id}/metrics", metric, api.login(other.email))
        assertEquals(404, refused.response.status, "another doctor's plan is not theirs to write to")
        assertEquals(0, fx.jdbc.queryForObject("SELECT count(*) FROM progress_metrics WHERE plan_id = ?", Int::class.java, UUID.fromString(planId)))
        assertEquals(201, api.post("/api/v1/patients/${patient.id}/metrics", metric, api.login(owner.email)).response.status, "the plan's own doctor still can")
    }

    @Test
    fun `a completion dated before the plan started is refused`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch)
        val patient = api.user(branch, Role.PATIENT)
        val pt = api.login(patient.email)
        fx.book(pt, fx.slot(doctor, hours++))
        val plan = api.body(
            api.post(
                "/api/v1/plans",
                mapOf(
                    "patientId" to patient.id, "title" to "Rehab", "startDate" to clock.today(branch.id!!).minusDays(3).toString(),
                    "steps" to listOf(mapOf("stepType" to "EXERCISE", "title" to "Bridge", "frequencyPerWeek" to 7)),
                ),
                api.login(doctor.email),
            ),
        )
        val step = plan.get("steps").get(0).get("id").asString()

        val early = api.post("/api/v1/plan-steps/$step/completions", mapOf("clientUuid" to UUID.randomUUID(), "completedAt" to Instant.now().minus(30, ChronoUnit.DAYS).toString()), pt)
        assertEquals(400, early.response.status)
        assertEquals("invalid-completion", api.code(early))
        val ok = api.post("/api/v1/plan-steps/$step/completions", mapOf("clientUuid" to UUID.randomUUID(), "completedAt" to Instant.now().minus(1, ChronoUnit.DAYS).toString()), pt)
        assertEquals(201, ok.response.status, "a date inside the plan's life is fine")
    }

    @Test
    fun `the api docs list the phase 2 and phase 3 paths`() {
        val paths = api.body(api.get("/v3/api-docs", null)).get("paths")
        listOf("/api/v1/plans", "/api/v1/plan-steps/{stepId}/completions", "/api/v1/patients/{patientId}/metrics", "/api/v1/appointments/{appointmentId}/session", "/api/v1/users/{userId}/permissions")
            .forEach { assertEquals(true, paths.has(it), "missing $it") }
    }

    @Test
    fun `two assistants racing to link one doctor produce exactly one link`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val assistants = (1..2).map { api.user(branch, Role.ASSISTANT) }
        val pool = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val results = assistants.map { a ->
            pool.submit(Callable {
                ready.countDown(); go.await()
                runCatching { tx.execute { links.link(doctor, a, manager.id!!, false) } }
            })
        }
        ready.await()
        go.countDown()
        val outcomes = results.map { it.get() }
        pool.shutdown()
        assertEquals(1, outcomes.count { it.isSuccess }, "results: $outcomes")
        val loser = outcomes.single { it.isFailure }.exceptionOrNull()
        assertEquals(true, loser is ConflictException, "the loser must be refused with a conflict, got $loser")
        assertEquals("doctor-has-assistant", (loser as ConflictException).code)
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM doctor_assistants WHERE doctor_id = ? AND unassigned_at IS NULL", Int::class.java, doctor.id))
    }
}
