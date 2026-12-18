package com.ta3afi.common.security

import com.ta3afi.common.config.AppProperties
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Everything stored for verification (OTP, invitation code, refresh token, QR token) is hashed here
 * with HMAC-SHA256 under a server-side key, never stored in plain text. A keyed hash matters for short
 * codes: a leaked table alone cannot be brute-forced offline.
 */
@Component
class HashService(props: AppProperties) {
    private val key = SecretKeySpec(props.hashKey.toByteArray(Charsets.UTF_8), "HmacSHA256")
    private val random = SecureRandom()

    init {
        require(props.hashKey.length >= 32) { "HASH_KEY must be at least 32 characters" }
    }

    fun hash(value: String): String =
        Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun matches(value: String, expectedHash: String): Boolean =
        MessageDigest.isEqual(hash(value).toByteArray(), expectedHash.toByteArray())

    /** Random URL-safe token (opaque refresh and QR tokens). */
    fun randomToken(bytes: Int = 32): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    /** Random mixed letters and digits, without look-alike characters (0/O, 1/I/L). */
    fun randomCode(length: Int): String =
        buildString { repeat(length) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

    private companion object {
        const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    }
}
