package com.ta3afi.devices

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

data class RegisterDeviceRequest(
    @field:NotBlank @field:Size(max = 4096) val fcmToken: String,
    @field:Pattern(regexp = "ANDROID|IOS") val platform: String,
    @field:Pattern(regexp = "ar|en") val locale: String = "ar",
)

/** The push token travels in the body, never in the URL, so it does not end up in access logs. */
data class UnregisterDeviceRequest(@field:NotBlank @field:Size(max = 4096) val fcmToken: String)

@RestController
@RequestMapping("/api/v1/me/devices")
@PreAuthorize("isAuthenticated()")
@Tag(name = "Me")
class DeviceController(private val service: DeviceService) {

    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Register (or refresh) this device for push notifications. A token moves to the latest user who registers it.")
    fun register(@Valid @RequestBody body: RegisterDeviceRequest) = service.register(body)

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Stop push notifications to this device (call on logout). Idempotent.")
    fun unregister(@Valid @RequestBody body: UnregisterDeviceRequest) = service.unregister(body.fcmToken)
}
