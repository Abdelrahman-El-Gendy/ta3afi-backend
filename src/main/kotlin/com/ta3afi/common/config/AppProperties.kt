package com.ta3afi.common.config

import org.springframework.boot.context.properties.ConfigurationProperties

/** All Ta3afi settings. Secrets come from environment variables only (see application.yml). */
@ConfigurationProperties(prefix = "ta3afi")
data class AppProperties(
    val jwt: Jwt,
    val cors: Cors = Cors(),
    val seed: Seed = Seed(),
    val mail: Mail = Mail(),
    val auth: Auth = Auth(),
    /** Key for HMAC-hashing OTPs, invitation codes, refresh tokens and QR tokens. Env HASH_KEY, at least 32 chars. */
    val hashKey: String,
    /** AES-256 key (base64 of 32 bytes) for encrypted columns: health profiles and clinical notes. Env ENCRYPTION_KEY. */
    val encryptionKey: String,
    val booking: Booking = Booking(),
    val paymob: Paymob = Paymob(),
) {
    /** Online payments stay unavailable until these are set. Keys come from environment variables only. */
    data class Paymob(
        val secretKey: String = "",
        val publicKey: String = "",
        val hmacSecret: String = "",
        val integrationIds: List<Int> = emptyList(),
        val baseUrl: String = "https://accept.paymob.com",
        val intentionPath: String = "/v1/intention/",
        val checkoutPath: String = "/unifiedcheckout/",
        val connectTimeoutMs: Int = 5000,
        val readTimeoutMs: Int = 10000,
    )

    data class Booking(
        /** Slots are generated this many days ahead (by the nightly job and when a schedule is saved). */
        val slotHorizonDays: Int = 28,
        /** How long a waiting patient may accept an offered (cancelled) slot. */
        val waitlistOfferMinutes: Long = 30,
        /** Still unanswered after the second reminder and this close to the start: mark UNCONFIRMED. */
        val unconfirmedLeadHours: Long = 2,
        /** Minimum time between two reminders of one appointment. */
        val reminderMinGapMinutes: Long = 60,
        val suggestionWindowDays: Int = 14,
        val maxSuggestions: Int = 5,
    )

    data class Auth(
        val otpTtlMinutes: Long = 10,
        val otpMaxAttempts: Int = 5,
        val invitationTtlDays: Long = 7,
        val refreshTokenTtlDays: Long = 30,
        val qrTtlMinutes: Long = 10,
        val maxFailedLogins: Int = 5,
        val lockMinutes: Long = 15,
        /** Base of the link in the approval email; the app opens it and posts the OTP to /auth/verify-otp. */
        val verifyLinkBase: String = "https://app.ta3afi.local/verify",
    )

    data class Jwt(
        /** HS256 secret, at least 32 bytes. */
        val secret: String,
        val issuer: String = "ta3afi-api",
        val accessTokenTtlMinutes: Long = 15,
    )

    data class Cors(
        val allowedOrigins: List<String> = emptyList(),
        val allowedMethods: List<String> = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"),
        val allowedHeaders: List<String> = listOf("Authorization", "Content-Type", "Accept-Language", "Idempotency-Key"),
        val maxAgeSeconds: Long = 3600,
    )

    /** One-time first-manager seed. Runs only when [enabled] and all values are provided. */
    data class Seed(
        val enabled: Boolean = false,
        val branchName: String = "",
        val managerEmail: String = "",
        val managerPassword: String = "",
        val managerFirstName: String = "Manager",
        val managerLastName: String = "",
    )

    data class Mail(val from: String = "no-reply@ta3afi.local")
}
