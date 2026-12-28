package com.ta3afi.common.notification

import org.slf4j.LoggerFactory
import org.springframework.context.MessageSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.Locale
import java.util.UUID

/** Localized emails by message key, in the recipient's own language. Failures are logged, never thrown. */
@Component
class LocalizedMailer(private val sender: EmailSender, private val messages: MessageSource) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun send(to: String, locale: String, key: String, vararg args: Any) {
        val l = Locale.forLanguageTag(locale)
        try {
            sender.send(
                EmailMessage(
                    to = to,
                    subject = messages.getMessage("email.$key.subject", args, l),
                    body = messages.getMessage("email.$key.body", args, l),
                ),
            )
        } catch (e: Exception) {
            log.warn("Could not send '{}' email: {}", key, e.javaClass.simpleName)
        }
    }
}

/** In-app inbox (`notifications` table). A push is sent as a copy to each of the user's devices. */
@Component
class NotificationInbox(
    private val jdbc: JdbcTemplate,
    private val json: JsonMapper,
    private val push: PushSender,
    private val messages: MessageSource,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun notify(userId: UUID, branchId: UUID, type: String, key: String, params: Map<String, String> = emptyMap(), data: Map<String, String> = emptyMap()) {
        jdbc.update(
            "INSERT INTO notifications (branch_id, user_id, type, title_key, body_key, params, data) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)",
            branchId, userId, type, "notification.$key.title", "notification.$key.body",
            json.writeValueAsString(params), json.writeValueAsString(data),
        )
        val devices = jdbc.queryForList("SELECT fcm_token, locale FROM device_tokens WHERE user_id = ? AND revoked_at IS NULL", userId)
        // The inbox row is part of the caller's transaction; the push leaves only once that transaction has committed,
        // so a rollback never leaves a push for a change that did not happen.
        afterCommit { pushTo(devices, key, params, data) }
    }

    fun notifyManagers(branchId: UUID, type: String, key: String, params: Map<String, String> = emptyMap(), data: Map<String, String> = emptyMap()) {
        jdbc.queryForList("SELECT id FROM users WHERE branch_id = ? AND role = 'MANAGER' AND status = 'VERIFIED' AND deleted_at IS NULL", UUID::class.java, branchId)
            .filterNotNull().forEach { notify(it, branchId, type, key, params, data) }
    }

    private fun afterCommit(action: () -> Unit) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() = action()
            })
        } else {
            action()
        }
    }

    private fun pushTo(devices: List<Map<String, Any?>>, key: String, params: Map<String, String>, data: Map<String, String>) {
        for (d in devices) {
            val locale = Locale.forLanguageTag(d["locale"] as String)
            val args = params.values.toTypedArray()
            try {
                push.send(
                    PushMessage(
                        d["fcm_token"] as String,
                        messages.getMessage("notification.$key.title", args, locale),
                        messages.getMessage("notification.$key.body", args, locale),
                        data,
                    ),
                )
            } catch (e: Exception) {
                log.warn("Push failed for a device: {}", e.javaClass.simpleName)
            }
        }
    }
}
