package com.ta3afi.approvals

import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.UserStatus
import com.ta3afi.users.toResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.data.web.PageableDefault
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** The approved account, plus what happened to the invited doctor link: null, LINKED, or why it was skipped (e.g. doctor-has-assistant). */
data class ApprovalResponse(val user: com.ta3afi.users.UserResponse, val assistantLink: String?)

data class DeclineRequest(@field:NotBlank @field:Size(max = 500) val reason: String)

@RestController
@RequestMapping("/api/v1/approvals")
@PreAuthorize("hasRole('MANAGER')")
@Tag(name = "Approvals")
class ApprovalController(private val service: ApprovalService) {

    @GetMapping
    @Operation(summary = "Doctor and assistant signup requests (default status PENDING)")
    fun list(
        @RequestParam(defaultValue = "PENDING") status: UserStatus,
        @PageableDefault(size = 20, sort = ["createdAt"], direction = Sort.Direction.ASC) pageable: Pageable,
    ) = PageResponse.of(service.list(status, pageable)) { it.toResponse() }

    @PostMapping("/{userId}/approve")
    @Operation(summary = "Approve: the user gets an email link with an OTP to confirm and join")
    fun approve(@PathVariable userId: UUID) = service.approve(userId).let { ApprovalResponse(it.user.toResponse(), it.assistantLink) }

    @PostMapping("/{userId}/decline")
    @Operation(summary = "Decline with a mandatory reason")
    fun decline(@PathVariable userId: UUID, @Valid @RequestBody body: DeclineRequest) = service.decline(userId, body.reason).toResponse()
}
