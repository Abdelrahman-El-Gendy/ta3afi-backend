package com.ta3afi.permissions

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import com.ta3afi.users.CurrentUserService
import java.util.UUID

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Permissions")
class PermissionController(private val service: PermissionService, private val current: CurrentUserService) {

    @GetMapping("/permissions")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "All grantable permissions")
    fun catalog() = service.catalog().also { current.user() } // live account check, like every other endpoint

    @GetMapping("/me/permissions")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Extra permissions granted to me (managers hold all)")
    fun mine() = service.granted(current.user().id!!)

    @GetMapping("/users/{userId}/permissions")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Permissions granted to a user")
    fun ofUser(@PathVariable userId: UUID) = service.grantedTo(userId)

    @PutMapping("/users/{userId}/permissions/{code}")
    @PreAuthorize("hasRole('MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Grant a permission to a doctor or assistant")
    fun grant(@PathVariable userId: UUID, @PathVariable code: String) = service.grant(userId, code)

    @DeleteMapping("/users/{userId}/permissions/{code}")
    @PreAuthorize("hasRole('MANAGER')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Revoke a permission")
    fun revoke(@PathVariable userId: UUID, @PathVariable code: String) = service.revoke(userId, code)
}
