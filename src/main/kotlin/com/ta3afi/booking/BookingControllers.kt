package com.ta3afi.booking

import com.ta3afi.common.web.PageResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.data.web.PageableDefault
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val STAFF = "hasAnyRole('MANAGER','DOCTOR','ASSISTANT')"
private const val EVERYONE = "hasAnyRole('MANAGER','DOCTOR','ASSISTANT','PATIENT')"
private const val ASSIGNER = "hasRole('MANAGER') or hasPermission(null, 'APPOINTMENT_ASSIGN')"

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Scheduling")
class SchedulingController(private val schedules: ScheduleService, private val slots: SlotService, private val holidays: HolidayService) {

    @PostMapping("/doctors/{doctorId}/schedules")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('MANAGER','DOCTOR')")
    @Operation(summary = "Add a weekly working pattern. A doctor edits only their own; a manager any doctor of the branch. Slots are generated from it.")
    fun createSchedule(@PathVariable doctorId: UUID, @Valid @RequestBody body: ScheduleRequest) = schedules.create(doctorId, body)

    @GetMapping("/doctors/{doctorId}/schedules")
    @PreAuthorize(STAFF)
    @Operation(summary = "A doctor's weekly working patterns")
    fun listSchedules(@PathVariable doctorId: UUID, @PageableDefault(size = 20) pageable: Pageable) = schedules.list(doctorId, pageable)

    @DeleteMapping("/schedules/{id}")
    @PreAuthorize("hasAnyRole('MANAGER','DOCTOR')")
    @Operation(summary = "Remove a working pattern; its future open slots close (SCHEDULE_CHANGE)")
    fun deleteSchedule(@PathVariable id: UUID) = schedules.delete(id)

    @GetMapping("/doctors/{doctorId}/slots")
    @PreAuthorize(EVERYONE)
    @Operation(summary = "Slots of a doctor. Patients see only bookable (OPEN) slots; staff see every status. At most 62 days per call.")
    fun listSlots(
        @PathVariable doctorId: UUID,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) from: Instant?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) to: Instant?,
        @PageableDefault(size = 50) pageable: Pageable,
    ) = slots.list(doctorId, from, to, pageable)

    @PostMapping("/doctors/{doctorId}/slots/generate")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Generate slots for a date range now (the nightly job does it automatically). Returns the number of new slots.")
    fun generate(
        @PathVariable doctorId: UUID,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) from: LocalDate,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) to: LocalDate,
    ) = mapOf("created" to slots.generateFor(doctorId, from, to))

    @PostMapping("/slots/{id}/close")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Close an open slot manually")
    fun close(@PathVariable id: UUID) = slots.closeManually(id)

    @PostMapping("/slots/{id}/reopen")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Reopen a slot that was closed manually")
    fun reopen(@PathVariable id: UUID) = slots.reopenManually(id)

    @PostMapping("/holidays")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Add a branch holiday. It closes the day's slots; booked appointments move to REASSIGN_NEEDED.")
    fun createHoliday(@Valid @RequestBody body: HolidayRequest) = holidays.create(body)

    @GetMapping("/holidays")
    @PreAuthorize(EVERYONE)
    @Operation(summary = "Upcoming branch holidays")
    fun listHolidays(
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) from: LocalDate?,
        @PageableDefault(size = 50) pageable: Pageable,
    ) = holidays.list(from, pageable)

    @DeleteMapping("/holidays/{id}")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Remove a holiday; its slots reopen")
    fun deleteHoliday(@PathVariable id: UUID) = holidays.delete(id)
}

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Equipment")
class EquipmentController(private val service: EquipmentService) {

    @PostMapping("/equipment")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasPermission(null, 'EQUIPMENT_MANAGE')")
    @Operation(summary = "Add a device. Managers, or users granted EQUIPMENT_MANAGE.")
    fun create(@Valid @RequestBody body: EquipmentRequest) = service.create(body)

    @PutMapping("/equipment/{id}")
    @PreAuthorize("hasPermission(null, 'EQUIPMENT_MANAGE')")
    @Operation(summary = "Change a device (name, count, status AVAILABLE/MAINTENANCE/BROKEN)")
    fun update(@PathVariable id: UUID, @Valid @RequestBody body: EquipmentRequest) = service.update(id, body)

    @DeleteMapping("/equipment/{id}")
    @PreAuthorize("hasPermission(null, 'EQUIPMENT_MANAGE')")
    @Operation(summary = "Remove a device that no upcoming appointment needs")
    fun delete(@PathVariable id: UUID) = service.delete(id)

    @GetMapping("/equipment")
    @PreAuthorize(STAFF)
    @Operation(summary = "Devices of the branch")
    fun list(@PageableDefault(size = 50) pageable: Pageable) = service.list(pageable)
}

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Booking")
class BookingController(
    private val appointments: AppointmentService,
    private val waiting: WaitingListService,
    private val suggestions: SuggestionService,
    private val arrivals: ArrivalService,
    private val directory: DoctorDirectoryService,
) {
    @GetMapping("/doctors")
    @PreAuthorize(EVERYONE)
    @Operation(summary = "Doctors of the branch, optionally by specialty (to choose a specific doctor)")
    fun doctors(@RequestParam(required = false) specialtyId: Short?, @PageableDefault(size = 20) pageable: Pageable) = directory.list(specialtyId, pageable)

    @PostMapping("/booking/suggestions")
    @PreAuthorize("hasAnyRole('PATIENT','MANAGER')")
    @Operation(summary = "Describe the condition and get suggested doctors with their next free slot. Suggestions only: nothing is booked.")
    fun suggest(@Valid @RequestBody body: SuggestionRequest) = suggestions.suggest(body)

    @PostMapping("/appointments")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "Book a slot. Confirmed by the server only; 409 if the slot, the patient's time or a device is taken. Send Idempotency-Key (UUID) so retries never double-book.")
    fun book(@Valid @RequestBody body: BookRequest, @RequestHeader("Idempotency-Key", required = false) key: UUID?) = appointments.bookAsPatient(body, key)

    @PostMapping("/appointments/manager-booking")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(ASSIGNER)
    @Operation(summary = "Book a slot for a patient (manager, or APPOINTMENT_ASSIGN)")
    fun managerBook(@Valid @RequestBody body: ManagerBookRequest) = appointments.bookAsManager(body)

    @GetMapping("/appointments")
    @PreAuthorize(EVERYONE)
    @Operation(summary = "Appointments in the caller's scope: patient own, doctor own, assistant the linked doctor's schedule, manager the branch. Supports updatedSince for sync.")
    fun list(
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) doctorId: UUID?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) from: Instant?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) to: Instant?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) updatedSince: Instant?,
        @PageableDefault(size = 20, sort = ["createdAt"], direction = Sort.Direction.DESC) pageable: Pageable,
    ): PageResponse<AppointmentResponse> = appointments.list(status, doctorId, from, to, updatedSince, pageable)

    @GetMapping("/appointments/{id}")
    @PreAuthorize(EVERYONE)
    @Operation(summary = "One appointment, shaped for the caller's role")
    fun get(@PathVariable id: UUID) = appointments.get(id)

    @PostMapping("/appointments/{id}/confirm")
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "The patient confirms attendance (answer to a reminder)")
    fun confirm(@PathVariable id: UUID) = appointments.confirm(id)

    @PostMapping("/appointments/{id}/cancel")
    @PreAuthorize("hasRole('PATIENT') or $ASSIGNER")
    @Operation(summary = "Cancel. The slot is freed at once and offered to the waiting list.")
    fun cancel(@PathVariable id: UUID, @Valid @RequestBody(required = false) body: CancelRequest?) = appointments.cancel(id, body?.reason)

    @PutMapping("/appointments/{id}/assignment")
    @PreAuthorize(ASSIGNER)
    @Operation(summary = "Assign or reassign an appointment to another slot (and so another doctor)")
    fun assign(@PathVariable id: UUID, @Valid @RequestBody body: AssignRequest) = appointments.assign(id, body.slotId!!)

    @PostMapping("/qr/arrival")
    @PreAuthorize("hasAnyRole('MANAGER','ASSISTANT') or hasPermission(null, 'PATIENT_CHECKIN')")
    @Operation(summary = "Scan a patient's QR: returns their assignment (doctor, time, devices) and records the arrival")
    fun arrival(@Valid @RequestBody body: ArrivalRequest) = arrivals.recordArrival(body.token)

    @PostMapping("/waiting-list")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "Join the waiting list for a doctor or a specialty; a cancelled slot is offered to the oldest matching request")
    fun join(@Valid @RequestBody body: WaitRequest) = waiting.join(body)

    @GetMapping("/waiting-list")
    @PreAuthorize("hasAnyRole('PATIENT','MANAGER')")
    @Operation(summary = "Open waiting-list entries: the patient's own, or the branch's for a manager")
    fun waitingList(@PageableDefault(size = 20) pageable: Pageable) = waiting.list(pageable)

    @DeleteMapping("/waiting-list/{id}")
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "Leave the waiting list")
    fun leave(@PathVariable id: UUID) = waiting.cancel(id)

    @PostMapping("/waiting-list/{id}/accept")
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "Accept the offered slot (books it, with every normal booking check)")
    fun accept(@PathVariable id: UUID) = waiting.accept(id)

    @PostMapping("/waiting-list/{id}/decline")
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "Decline the offered slot and leave the list")
    fun decline(@PathVariable id: UUID) = waiting.decline(id)
}
