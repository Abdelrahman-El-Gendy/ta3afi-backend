package com.ta3afi.common.crypto

import com.ta3afi.common.config.AppProperties
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Application-level encryption for medical columns (`*_enc`): AES-256-GCM, a fresh random 96-bit IV per value,
 * stored as `iv || ciphertext+tag`. The additional authenticated data ties a value to its row and column, so a
 * ciphertext copied to another row or column fails to decrypt instead of leaking.
 * The key comes from ENCRYPTION_KEY; every row stores `encryption_key_version` so a key ring can be added later.
 */
@Component
class FieldCipher(props: AppProperties) {
    private val key: SecretKeySpec
    private val random = SecureRandom()

    init {
        val raw = runCatching { Base64.getDecoder().decode(props.encryptionKey.trim()) }.getOrNull()
        require(raw != null && raw.size == 32) { "ENCRYPTION_KEY must be the base64 of exactly 32 bytes (openssl rand -base64 32)" }
        key = SecretKeySpec(raw, "AES")
    }

    fun encrypt(plain: String?, aad: String): ByteArray? {
        if (plain == null) return null
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(ALGORITHM).apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            updateAAD(aad.toByteArray(Charsets.UTF_8))
        }
        return iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    }

    /** [keyVersion] is the row's `encryption_key_version`; only version 1 exists today. */
    fun decrypt(data: ByteArray?, aad: String, keyVersion: Int = CURRENT_VERSION): String? {
        if (data == null) return null
        require(keyVersion == CURRENT_VERSION) { "Unknown encryption key version $keyVersion" }
        val cipher = Cipher.getInstance(ALGORITHM).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, data.copyOfRange(0, IV_BYTES)))
            updateAAD(aad.toByteArray(Charsets.UTF_8))
        }
        return String(cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES), Charsets.UTF_8)
    }

    companion object {
        const val CURRENT_VERSION = 1
        private const val ALGORITHM = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
    }
}
