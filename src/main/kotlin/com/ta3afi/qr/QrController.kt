package com.ta3afi.qr

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class ResolveQrRequest(@field:NotBlank @field:Size(max = 200) val token: String)

@RestController
@RequestMapping("/api/v1/qr")
@Tag(name = "QR identifier")
class QrController(private val service: QrService) {

    @PostMapping("/resolve")
    @PreAuthorize("hasRole('MANAGER') or hasPermission(null, 'PATIENT_CHECKIN')")
    @Operation(summary = "Resolve a scanned QR token to an identity. Needs the manager role or the PATIENT_CHECKIN permission.")
    fun resolve(@Valid @RequestBody body: ResolveQrRequest) = service.resolve(body.token)
}
