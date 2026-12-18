package com.ta3afi.devices

import com.ta3afi.users.CurrentUserService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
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
class DeviceController(private val jdbc: JdbcTemplate, private val current: CurrentUserService) {

    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Register (or refresh) this device for push notifications. A token moves to the latest user who registers it.")
    fun register(@Valid @RequestBody body: RegisterDeviceRequest) {
        jdbc.update(
            """
            INSERT INTO device_tokens (user_id, platform, fcm_token, locale) VALUES (?, ?, ?, ?)
            ON CONFLICT (fcm_token) DO UPDATE
              SET user_id = EXCLUDED.user_id, platform = EXCLUDED.platform, locale = EXCLUDED.locale,
                  last_seen_at = now(), revoked_at = NULL, updated_at = now()
            """.trimIndent(),
            current.user().id, body.platform, body.fcmToken, body.locale,
        )
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Stop push notifications to this device (call on logout). Idempotent.")
    fun unregister(@Valid @RequestBody body: UnregisterDeviceRequest) {
        jdbc.update(
            "UPDATE device_tokens SET revoked_at = now(), updated_at = now() WHERE fcm_token = ? AND user_id = ? AND revoked_at IS NULL",
            body.fcmToken, current.user().id,
        )
    }
}
