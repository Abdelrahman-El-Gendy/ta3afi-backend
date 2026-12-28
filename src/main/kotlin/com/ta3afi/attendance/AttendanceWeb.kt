package com.ta3afi.attendance

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Pageable
import org.springframework.data.web.PageableDefault
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.util.UUID

private const val DOCTOR = "hasRole('DOCTOR')"
private const val MANAGER = "hasRole('MANAGER')"

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Attendance")
class AttendanceController(private val attendance: AttendanceService, private val payroll: PayrollService) {

    @PostMapping("/attendance/consent")
    @PreAuthorize(DOCTOR)
    @Operation(summary = "Consent to geofence location reports")
    fun consent(@Valid @RequestBody body: ConsentRequest) = attendance.consent(body)

    @DeleteMapping("/attendance/consent")
    @PreAuthorize(DOCTOR)
    @Operation(summary = "Withdraw location consent")
    fun revoke() = attendance.revokeConsent()

    @GetMapping("/attendance/zone")
    @PreAuthorize(DOCTOR)
    @Operation(summary = "The branch's geofence, for the app to watch (no other settings)")
    fun zone() = attendance.zone()

    @PostMapping("/attendance/check-in")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(DOCTOR)
    @Operation(summary = "Check in. The time is the server's; coordinates are only used to decide inside or outside the zone. Pressing the manual button is consent to send them once.")
    fun checkIn(@Valid @RequestBody body: AttendanceRequest) = attendance.checkIn(body)

    @PostMapping("/attendance/check-out")
    @PreAuthorize(DOCTOR)
    @Operation(summary = "Check out")
    fun checkOut(@Valid @RequestBody body: AttendanceRequest) = attendance.checkOut(body)

    @GetMapping("/attendance/me")
    @PreAuthorize(DOCTOR)
    @Operation(summary = "My attendance history (late minutes, never amounts)")
    fun mine(@PageableDefault(size = 30) pageable: Pageable) = attendance.mine(pageable)

    @GetMapping("/attendance")
    @PreAuthorize(MANAGER)
    @Operation(summary = "Attendance of the branch on a day (default today)")
    fun branch(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate?, @PageableDefault(size = 50) pageable: Pageable) =
        attendance.branch(date, pageable)

    @PostMapping("/staff/{userId}/compensation")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(MANAGER)
    @Operation(summary = "Set salary and late rate from a date (audit-logged)")
    fun setCompensation(@PathVariable userId: UUID, @Valid @RequestBody body: CompensationRequest) = payroll.setCompensation(userId, body)

    @GetMapping("/staff/{userId}/compensation")
    @PreAuthorize(MANAGER)
    @Operation(summary = "Compensation history")
    fun compensation(@PathVariable userId: UUID, @PageableDefault(size = 20) pageable: Pageable) = payroll.compensation(userId, pageable)

    @GetMapping("/penalties")
    @PreAuthorize(MANAGER)
    @Operation(summary = "Lateness deductions, optionally by status")
    fun penalties(@RequestParam(required = false) status: String?, @PageableDefault(size = 20) pageable: Pageable) = payroll.penalties(status, pageable)

    @PostMapping("/penalties/{id}/confirm")
    @PreAuthorize(MANAGER)
    @Operation(summary = "Confirm a proposed deduction")
    fun confirm(@PathVariable id: UUID, @Valid @RequestBody(required = false) body: DecisionRequest?) = payroll.decide(id, "CONFIRMED", body?.note)

    @PostMapping("/penalties/{id}/waive")
    @PreAuthorize(MANAGER)
    @Operation(summary = "Waive a proposed deduction")
    fun waive(@PathVariable id: UUID, @Valid @RequestBody(required = false) body: DecisionRequest?) = payroll.decide(id, "WAIVED", body?.note)
}

@Component
class AttendanceJobs(private val attendance: AttendanceService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "15 */5 * * * *")
    @SchedulerLock(name = "lateAttendance", lockAtMostFor = "PT4M", lockAtLeastFor = "PT30S")
    fun lateAttendance() {
        val n = attendance.sweep()
        if (n > 0) log.info("Attendance sweep changed {} records", n)
    }
}
