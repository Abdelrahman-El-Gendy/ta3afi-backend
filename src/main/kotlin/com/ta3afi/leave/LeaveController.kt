package com.ta3afi.leave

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
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val REQUESTER = "hasAnyRole('DOCTOR','ASSISTANT')"

@RestController
@RequestMapping("/api/v1/leave-requests")
@Tag(name = "Leave")
class LeaveController(private val service: LeaveService) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(REQUESTER)
    @Operation(summary = "Ask for leave")
    fun request(@Valid @RequestBody body: LeaveRequestBody) = service.request(body)

    @GetMapping
    @PreAuthorize("hasAnyRole('MANAGER','DOCTOR','ASSISTANT')")
    @Operation(summary = "Own requests; a doctor also the linked assistant's; a manager the branch's")
    fun list(@RequestParam(required = false) status: String?, @PageableDefault(size = 20) pageable: Pageable) = service.list(status, pageable)

    @PostMapping("/{id}/cancel")
    @PreAuthorize(REQUESTER)
    @Operation(summary = "Withdraw a pending request")
    fun cancel(@PathVariable id: UUID) = service.cancel(id)

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Approve: closes a doctor's slots and queues booked patients for reassignment")
    fun approve(@PathVariable id: UUID) = service.approve(id)

    @PostMapping("/{id}/decline")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Decline with a reason, which is sent to the requester")
    fun decline(@PathVariable id: UUID, @Valid @RequestBody body: DeclineRequest) = service.decline(id, body.reason!!)
}
