package com.ta3afi.payments

import com.ta3afi.common.config.AppProperties
import com.ta3afi.support.PaymobCallbacks.callback
import com.ta3afi.support.PaymobCallbacks.sign
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/**
 * The signed values are joined without separators, so a signature alone does not say where one ends and the next
 * begins. Each case below keeps the genuine signature and moves characters between neighbouring fields.
 */
class PaymobSignatureTest {
    private val json = JsonMapper.builder().build()
    private val signature = PaymobSignature(
        AppProperties(
            jwt = AppProperties.Jwt("x".repeat(40)), hashKey = "x".repeat(40), encryptionKey = "x",
            paymob = AppProperties.Paymob(hmacSecret = "test-paymob-hmac", integrationIds = listOf(1)),
        ),
    )
    private val genuine = callback("987654", 10_000, txn = 12345)

    @Suppress("UNCHECKED_CAST")
    private fun verify(changes: Map<String, Any?>): GatewayTransaction? {
        val obj = genuine.getValue("obj") as Map<String, Any?>
        val body = genuine + ("obj" to obj + changes)
        return signature.verify(json.valueToTree(body), sign(genuine))
    }

    @Test
    fun `the genuine callback verifies`() = assertNotNull(verify(emptyMap())).let { }

    @Test
    fun `digits moved from the transaction id into the integration id are refused`() =
        assertNull(verify(mapOf("id" to 1234, "integration_id" to 51)))

    @Test
    fun `digits moved from the date into the amount are refused`() =
        assertNull(verify(mapOf("amount_cents" to 100002026, "created_at" to "-01-01T10:00:00.000000")))

    @Test
    fun `characters moved between the date and the currency are refused`() =
        assertNull(verify(mapOf("created_at" to "2026-01-01T10:00:00.000000E", "currency" to "GP")))

    @Test
    fun `flags that are not exactly true or false are refused`() =
        assertNull(verify(mapOf("is_voided" to "fals", "order" to mapOf("id" to "e987654"))))

    @Test
    fun `characters moved between the owner and a flag are refused`() =
        assertNull(verify(mapOf("owner" to "7f", "pending" to "alse")))
}
