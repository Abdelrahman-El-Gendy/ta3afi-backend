package com.ta3afi.common

import com.ta3afi.common.audit.ExecutionTimeAspect
import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.config.StartupGuard
import com.ta3afi.common.notification.EmailMessage
import com.ta3afi.common.notification.LoggingPushSender
import com.ta3afi.common.notification.PushMessage
import com.ta3afi.common.notification.SmtpEmailSender
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mock.env.MockEnvironment
import org.springframework.stereotype.Service
import java.util.Properties

@Service
open class Greeter {
    open fun greet(name: String) = "hello $name"
    open fun fail(): String = throw IllegalStateException("boom")
}

class InfrastructureUnitTest {

    @Test
    fun `execution time aspect returns the result and lets exceptions through`() {
        val proxy = AspectJProxyFactory(Greeter()).apply { addAspect(ExecutionTimeAspect()) }.getProxy<Greeter>()
        assertEquals("hello Ta3afi", proxy.greet("Ta3afi"))
        assertThrows<IllegalStateException> { proxy.fail() }
    }

    @Test
    fun `smtp sender builds a UTF-8 message with the configured from address`() {
        val sender = mockk<JavaMailSender>(relaxed = true)
        val mime = MimeMessage(Session.getInstance(Properties()))
        every { sender.createMimeMessage() } returns mime
        SmtpEmailSender(sender, "no-reply@ta3afi.test").send(EmailMessage("user@example.com", "رمز التحقق", "Code: ABC"))
        verify { sender.send(mime) }
        assertEquals("no-reply@ta3afi.test", mime.from[0].toString())
        assertEquals("user@example.com", mime.allRecipients[0].toString())
        assertTrue(mime.subject.contains("رمز"))
    }

    @Test
    fun `fake push sender does not throw`() {
        assertDoesNotThrow { LoggingPushSender().send(PushMessage("token-value", "title", "body")) }
    }

    private fun props(secret: String, hash: String) = AppProperties(jwt = AppProperties.Jwt(secret = secret), hashKey = hash, encryptionKey = "x")

    @Test
    fun `startup guard rejects example placeholder secrets outside local`() {
        val real = "x".repeat(40)
        val prod = MockEnvironment().apply { setActiveProfiles("prod") }
        assertThrows<IllegalStateException> { StartupGuard(props("change-me-to-a-long-random-string-of-32-chars-min", real), prod).afterPropertiesSet() }
        assertThrows<IllegalStateException> { StartupGuard(props(real, "change-me-another-long-random-string-32-chars-min"), prod).afterPropertiesSet() }
        assertDoesNotThrow { StartupGuard(props(real, real), prod).afterPropertiesSet() }
        val local = MockEnvironment().apply { setActiveProfiles("local") }
        assertDoesNotThrow { StartupGuard(props("change-me-to-a-long-random-string-of-32-chars-min", real), local).afterPropertiesSet() }
    }
}
