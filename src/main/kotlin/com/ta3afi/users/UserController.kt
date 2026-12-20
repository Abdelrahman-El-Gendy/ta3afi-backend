package com.ta3afi.users

import com.ta3afi.common.web.PageResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class CreateManagerRequest(
    @field:NotBlank @field:Email @field:Size(max = 254) val email: String,
    @field:NotBlank @field:Size(min = com.ta3afi.auth.PASSWORD_MIN, max = 64) val password: String,
    @field:NotBlank @field:Size(max = 100) val firstName: String,
    @field:NotBlank @field:Size(max = 100) val lastName: String,
    @field:Pattern(regexp = "ar|en") val preferredLocale: String = "ar",
)

@RestController
@RequestMapping("/api/v1/users")
@PreAuthorize("hasRole('MANAGER')")
@Tag(name = "User management (manager)")
class UserController(private val service: UserAdminService) {

    @GetMapping
    @Operation(summary = "List users of the manager's branch")
    fun list(
        @RequestParam(required = false) role: Role?,
        @RequestParam(required = false) status: UserStatus?,
        @PageableDefault(size = 20, sort = ["createdAt"], direction = Sort.Direction.DESC) pageable: Pageable,
    ) = PageResponse.of(service.list(role, status, pageable)) { it.toResponse() }

    @PostMapping("/managers")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add another manager, bound to the caller's branch")
    fun createManager(@Valid @RequestBody b: CreateManagerRequest) =
        service.createManager(b.email, b.password, b.firstName, b.lastName, b.preferredLocale).toResponse()

    @PostMapping("/{id}/promote")
    @Operation(summary = "Promote a verified user to manager")
    fun promote(@PathVariable id: UUID) = service.promote(id).toResponse()

    @PostMapping("/{id}/suspend")
    @Operation(summary = "Suspend an account and end its sessions")
    fun suspend(@PathVariable id: UUID) = service.suspend(id).toResponse()

    @PostMapping("/{id}/reactivate")
    @Operation(summary = "Reactivate a suspended account")
    fun reactivate(@PathVariable id: UUID) = service.reactivate(id).toResponse()

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Remove a user (soft delete; history is kept)")
    fun remove(@PathVariable id: UUID) = service.remove(id)
}
