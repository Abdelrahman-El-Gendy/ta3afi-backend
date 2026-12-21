package com.ta3afi.users

import com.ta3afi.qr.QrService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/me")
@PreAuthorize("isAuthenticated()")
@Tag(name = "Me")
class MeController(private val current: CurrentUserService, private val qr: QrService) {

    @GetMapping
    @Operation(summary = "The authenticated user")
    fun me() = current.user().toResponse()

    @PostMapping("/qr")
    @Operation(summary = "Issue a new short-lived QR token (the previous one stops working). Contains no personal data.")
    fun renewQr() = qr.issue()
}
