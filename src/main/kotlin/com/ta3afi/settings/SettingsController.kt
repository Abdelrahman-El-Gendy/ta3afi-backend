package com.ta3afi.settings

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/settings")
@Tag(name = "Settings")
class SettingsController(private val service: SettingsService) {

    @GetMapping
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "The branch settings")
    fun get() = service.mine()

    @PutMapping
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Replace the branch settings (audit-logged)")
    fun update(@Valid @RequestBody body: BranchSettings) = service.update(body)
}
