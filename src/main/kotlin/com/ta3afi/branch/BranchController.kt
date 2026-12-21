package com.ta3afi.branch

import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.security.CurrentUser
import com.ta3afi.common.web.PageResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springdoc.core.annotations.ParameterObject
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.data.web.PageableDefault
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/branches")
@Tag(name = "Branches")
class BranchController(private val service: BranchService) {

    @GetMapping
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "List branches (paginated: ?page=0&size=20&sort=name,asc)")
    fun list(@ParameterObject @PageableDefault(size = 20, sort = ["name"], direction = Sort.Direction.ASC) pageable: Pageable) =
        PageResponse.of(service.list(pageable)) { it.toResponse() }

    @GetMapping("/current")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "The branch of the authenticated user (from the token)")
    fun current(): BranchResponse {
        val branchId = CurrentUser.branchId() ?: throw NotFoundException("branch")
        return service.get(branchId).toResponse()
    }
}
