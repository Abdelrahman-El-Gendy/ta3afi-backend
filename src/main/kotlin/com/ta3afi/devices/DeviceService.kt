package com.ta3afi.devices

import com.ta3afi.users.CurrentUserService
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Push tokens of the logged-in user (`device_tokens`). */
@Service
class DeviceService(private val jdbc: JdbcTemplate, private val current: CurrentUserService) {

    /** Upsert: a token belongs to the latest user who registers it. */
    @Transactional
    fun register(request: RegisterDeviceRequest) {
        jdbc.update(
            """
            INSERT INTO device_tokens (user_id, platform, fcm_token, locale) VALUES (?, ?, ?, ?)
            ON CONFLICT (fcm_token) DO UPDATE
              SET user_id = EXCLUDED.user_id, platform = EXCLUDED.platform, locale = EXCLUDED.locale,
                  last_seen_at = now(), revoked_at = NULL, updated_at = now()
            """.trimIndent(),
            current.user().id, request.platform, request.fcmToken, request.locale,
        )
    }

    @Transactional
    fun unregister(fcmToken: String) {
        jdbc.update(
            "UPDATE device_tokens SET revoked_at = now(), updated_at = now() WHERE fcm_token = ? AND user_id = ? AND revoked_at IS NULL",
            fcmToken, current.user().id,
        )
    }

    /** Used when an account is suspended or removed: it must stop receiving pushes at once. */
    @Transactional
    fun revokeAllFor(userId: UUID): Int = jdbc.update(
        "UPDATE device_tokens SET revoked_at = now(), updated_at = now() WHERE user_id = ? AND revoked_at IS NULL", userId,
    )
}
