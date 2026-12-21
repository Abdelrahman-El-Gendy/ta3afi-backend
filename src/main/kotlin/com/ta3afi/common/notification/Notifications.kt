package com.ta3afi.common.notification

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper

data class EmailMessage(val to: String, val subject: String, val body: String, val html: Boolean = false)

data class PushMessage(val deviceToken: String, val title: String, val body: String, val data: Map<String, String> = emptyMap())

/** Provider-neutral. Resend or SendGrid can replace the SMTP implementation without touching callers. */
interface EmailSender {
    fun send(message: EmailMessage)
}

/** Provider-neutral. An FCM implementation replaces the fake in a later phase. */
interface PushSender {
    fun send(message: PushMessage)
}

/** SMTP implementation. Locally it delivers to MailHog (http://localhost:8025). */
class SmtpEmailSender(private val mailSender: JavaMailSender, private val from: String) : EmailSender {
    override fun send(message: EmailMessage) {
        val mime = mailSender.createMimeMessage()
        MimeMessageHelper(mime, "UTF-8").apply {
            setFrom(from)
            setTo(message.to)
            setSubject(message.subject)
            setText(message.body, message.html)
        }
        mailSender.send(mime)
    }
}

/** Local fake: logs that a push would be sent. The device token and body are never logged. */
class LoggingPushSender : PushSender {
    private val log = LoggerFactory.getLogger(javaClass)
    override fun send(message: PushMessage) {
        log.info("[fake-push] would send '{}' to a device (token length {})", message.title, message.deviceToken.length)
    }
}

@Configuration
class NotificationConfig {
    @Bean
    fun emailSender(mailSender: JavaMailSender, @Value("\${ta3afi.mail.from}") from: String): EmailSender =
        SmtpEmailSender(mailSender, from)

    @Bean
    fun pushSender(): PushSender = LoggingPushSender()
}
