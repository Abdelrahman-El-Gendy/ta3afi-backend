package com.ta3afi.specialties

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirements
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class SpecialtyResponse(val id: Short, val code: String, val nameEn: String, val nameAr: String)

/** Lookup list so the doctor signup screen knows which specialty ids it may send. Public and read-only. */
@RestController
@RequestMapping("/api/v1/specialties")
@Tag(name = "Specialties")
class SpecialtyController(private val service: SpecialtyService) {

    @GetMapping
    @PreAuthorize("permitAll()")
    @SecurityRequirements
    @Operation(summary = "Active specialties (public). Doctor signup sends one or more of these ids.")
    fun list(): List<SpecialtyResponse> = service.active()
}
