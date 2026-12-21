package com.ta3afi.invites

import com.ta3afi.common.web.PageResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.data.web.PageableDefault
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1/invitations")
@PreAuthorize("hasRole('MANAGER')")
@Tag(name = "Invitations")
class InvitationController(private val service: InvitationService) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a one-time invitation for a doctor or assistant. The code is shown only in this response and the email.")
    fun create(@Valid @RequestBody body: CreateInvitationRequest) = service.create(body)

    @GetMapping
    @Operation(summary = "List invitations of the branch")
    fun list(@PageableDefault(size = 20, sort = ["createdAt"], direction = Sort.Direction.DESC) pageable: Pageable) =
        PageResponse.of(service.list(pageable)) { it.toResponse() }

    @DeleteMapping("/{id}")
    @Operation(summary = "Revoke an unused invitation")
    fun revoke(@PathVariable id: UUID) = service.revoke(id).toResponse()
}
