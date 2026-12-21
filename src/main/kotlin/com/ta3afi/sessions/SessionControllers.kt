package com.ta3afi.sessions

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.data.domain.Pageable
import org.springframework.data.web.PageableDefault
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Sessions")
class SessionController(private val sessions: SessionService, private val metrics: MetricsService) {

    @PostMapping("/appointments/{appointmentId}/session")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "The treating doctor starts the session of an arrived patient (appointment becomes IN_PROGRESS)")
    fun start(@PathVariable appointmentId: UUID) = sessions.start(appointmentId)

    @GetMapping("/sessions/{id}")
    @PreAuthorize("hasAnyRole('DOCTOR','MANAGER')")
    @Operation(summary = "A session. The treating doctor gets the clinical notes; a manager only the summary (plus metrics when a complaint exists). Logged as a sensitive read.")
    fun get(@PathVariable id: UUID) = sessions.get(id)

    @PutMapping("/sessions/{id}/notes")
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "Write the clinical notes (encrypted at rest, visible only to this doctor) and the manager summary")
    fun notes(@PathVariable id: UUID, @Valid @RequestBody body: SessionNotesRequest) = sessions.updateNotes(id, body)

    @PostMapping("/sessions/{id}/complete")
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "Finish the session (appointment becomes COMPLETED) and record its progress metrics")
    fun complete(@PathVariable id: UUID, @Valid @RequestBody(required = false) body: CompleteSessionRequest?) = sessions.complete(id, body ?: CompleteSessionRequest())

    @GetMapping("/patients/{patientId}/history")
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "The patient's sessions across all doctors (treating doctors only; notes only on the caller's own sessions)")
    fun history(@PathVariable patientId: UUID, @PageableDefault(size = 20) pageable: Pageable) = sessions.history(patientId, pageable)

    @PostMapping("/patients/{patientId}/metrics")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "Record a progress metric (pain level 0 to 10, range of motion, strength)")
    fun record(@PathVariable patientId: UUID, @Valid @RequestBody body: RecordMetricRequest) = metrics.record(patientId, body)

    @GetMapping("/patients/{patientId}/metrics")
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "A patient's progress metrics for charts (treating doctors only, logged)")
    fun metricsOf(@PathVariable patientId: UUID, @RequestParam(required = false) type: String?, @PageableDefault(size = 50) pageable: Pageable) = metrics.listForDoctor(patientId, type, pageable)

    @GetMapping("/me/metrics")
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "My own progress metrics")
    fun mine(@RequestParam(required = false) type: String?, @PageableDefault(size = 50) pageable: Pageable) = metrics.mine(type, pageable)
}

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Treatment plans")
class PlanController(private val plans: PlanService) {

    @PostMapping("/plans")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "Create a treatment plan with steps for a patient the doctor treats")
    fun create(@Valid @RequestBody body: CreatePlanRequest) = plans.create(body)

    @GetMapping("/plans")
    @PreAuthorize("hasAnyRole('DOCTOR','PATIENT','MANAGER')")
    @Operation(summary = "Plans: the patient's own, the doctor's own, or a manager's summaries")
    fun list(@RequestParam(required = false) patientId: UUID?, @PageableDefault(size = 20) pageable: Pageable) = plans.list(patientId, pageable)

    @GetMapping("/plans/{id}")
    @PreAuthorize("hasAnyRole('DOCTOR','PATIENT','MANAGER')")
    @Operation(summary = "One plan. Patient and doctor see all of it; a manager sees the summary and adherence only (steps too when a complaint exists).")
    fun get(@PathVariable id: UUID) = plans.get(id)

    @PatchMapping("/plans/{id}")
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "Change a plan's title, status, end date, planned sessions or patient instructions")
    fun update(@PathVariable id: UUID, @Valid @RequestBody body: UpdatePlanRequest) = plans.update(id, body)

    @PostMapping("/plans/{id}/steps")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "Add a step (exercise, session, follow-up)")
    fun addStep(@PathVariable id: UUID, @Valid @RequestBody body: StepInput) = plans.addStep(id, body)

    @DeleteMapping("/plans/{id}/steps/{stepId}")
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "Remove a step (kept as history)")
    fun removeStep(@PathVariable id: UUID, @PathVariable stepId: UUID) = plans.removeStep(id, stepId)

    @GetMapping("/plans/{id}/adherence")
    @PreAuthorize("hasAnyRole('DOCTOR','PATIENT')")
    @Operation(summary = "Adherence percentage and per-step progress")
    fun adherence(@PathVariable id: UUID) = plans.adherence(id).adherence

    @PostMapping("/plan-steps/{stepId}/completions")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "The patient marks a step as done. clientUuid makes offline retries safe (the first result is returned again).")
    fun complete(@PathVariable stepId: UUID, @Valid @RequestBody body: CompletionRequest) = plans.complete(stepId, body)
}

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Clinical")
class ClinicalController(
    private val health: HealthProfileService,
    private val referrals: ReferralService,
    private val stats: DoctorStatsService,
) {
    @PutMapping("/patients/me/health-profile")
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "Save my allergies, past surgeries and medications (encrypted at rest)")
    fun saveHealth(@Valid @RequestBody body: HealthProfileRequest) = health.save(body)

    @GetMapping("/patients/me/health-profile")
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "My health profile")
    fun myHealth() = health.mine()

    @GetMapping("/patients/{patientId}/health-profile")
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "A patient's health profile. Treating doctors only; every read is logged.")
    fun healthOf(@PathVariable patientId: UUID) = health.forTreatingDoctor(patientId)

    @PostMapping("/referrals")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "Propose a referral to another doctor or specialty; a manager decides")
    fun propose(@Valid @RequestBody body: ReferralRequest) = referrals.propose(body)

    @GetMapping("/referrals")
    @PreAuthorize("hasAnyRole('DOCTOR','MANAGER')")
    @Operation(summary = "Referrals: a doctor's own (sent or received), or the branch's for a manager")
    fun referrals(@RequestParam(required = false) status: String?, @PageableDefault(size = 20) pageable: Pageable) = referrals.list(status, pageable)

    @PostMapping("/referrals/{id}/approve")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Approve a referral, choose the receiving doctor and optionally move an appointment to their slot")
    fun approve(@PathVariable id: UUID, @Valid @RequestBody(required = false) body: ApproveReferralRequest?) = referrals.approve(id, body ?: ApproveReferralRequest())

    @PostMapping("/referrals/{id}/reject")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Reject a referral with a note")
    fun reject(@PathVariable id: UUID, @Valid @RequestBody body: RejectReferralRequest) = referrals.reject(id, body)

    @GetMapping("/doctors/me/stats")
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "My sessions count, patients, upcoming load and average rating")
    fun myStats() = stats.mine()

    @GetMapping("/doctors/{doctorId}/stats")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "A doctor's stats (manager)")
    fun statsOf(@PathVariable doctorId: UUID) = stats.of(doctorId)
}
