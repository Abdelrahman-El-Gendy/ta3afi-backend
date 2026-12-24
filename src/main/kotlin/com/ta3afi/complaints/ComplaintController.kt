package com.ta3afi.complaints

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.data.domain.Pageable
import org.springframework.data.web.PageableDefault
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val READERS = "hasAnyRole('MANAGER','DOCTOR')"
private const val MANAGER = "hasRole('MANAGER')"

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Complaints")
class ComplaintController(private val service: ComplaintService) {

    @PostMapping("/appointments/{id}/feedback")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "Rate a completed session, optionally with a complaint")
    fun submit(@PathVariable id: UUID, @Valid @RequestBody body: FeedbackRequest) = service.submit(id, body)

    @GetMapping("/complaints")
    @PreAuthorize(READERS)
    @Operation(summary = "Manager: complaints with the patient. Doctor: the text only, anonymously.")
    fun list(@RequestParam(required = false) status: String?, @PageableDefault(size = 20) pageable: Pageable) = service.list(status, pageable)

    @GetMapping("/complaints/{id}")
    @PreAuthorize(READERS)
    @Operation(summary = "One complaint, shaped for the caller's role")
    fun get(@PathVariable id: UUID) = service.get(id)

    @PutMapping("/complaints/{id}/status")
    @PreAuthorize(MANAGER)
    @Operation(summary = "UNDER_REVIEW, or RESOLVED with a resolution note")
    fun status(@PathVariable id: UUID, @Valid @RequestBody body: StatusRequest) = service.changeStatus(id, body)

    @PostMapping("/complaints/{id}/notes")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(MANAGER)
    @Operation(summary = "Add an internal note")
    fun note(@PathVariable id: UUID, @Valid @RequestBody body: NoteRequest) = service.addNote(id, body.note!!)
}
