package com.ta3afi.assistants

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class LinkRequest(@field:NotNull val assistantId: UUID)

data class LinkResponse(val id: UUID, val doctorId: UUID, val assistantId: UUID, val chosenByDoctor: Boolean)

private fun DoctorAssistant.toResponse() = LinkResponse(id!!, doctorId, assistantId, chosenByDoctor)

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Doctor-assistant links")
class AssistantController(private val service: AssistantLinkService) {

    @PutMapping("/doctors/me/assistant")
    @PreAuthorize("hasRole('DOCTOR')")
    @Operation(summary = "A doctor chooses their assistant (one assistant per doctor)")
    fun choose(@Valid @RequestBody body: LinkRequest) = service.chooseAssistant(body.assistantId).toResponse()

    @PutMapping("/doctors/{doctorId}/assistant")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "A manager links an assistant to a doctor")
    fun managerLink(@PathVariable doctorId: UUID, @Valid @RequestBody body: LinkRequest) =
        service.managerLink(doctorId, body.assistantId).toResponse()

    @DeleteMapping("/assistants/{assistantId}/link")
    @PreAuthorize("hasRole('MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "A manager unlinks an assistant from their doctor")
    fun unlink(@PathVariable assistantId: UUID) = service.unlink(assistantId)
}
