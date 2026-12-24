package com.ta3afi.support

import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Builds and signs "transaction processed" callbacks the way Paymob does, with the test secret. */
object PaymobCallbacks {
    fun callback(
        order: String, cents: Long, success: Boolean = true, txn: Long = Math.abs(UUID.randomUUID().leastSignificantBits % 1_000_000_000),
        child: Boolean = false, pending: Boolean = false, voided: Boolean = false, auth: Boolean = false, capture: Boolean = false, currency: String = "EGP",
    ): Map<String, Any?> = mapOf(
        "type" to "TRANSACTION",
        "obj" to mapOf(
            "amount_cents" to cents, "created_at" to "2026-01-01T10:00:00.000000", "currency" to currency, "error_occured" to false,
            "has_parent_transaction" to child, "id" to txn, "integration_id" to 1, "is_3d_secure" to true, "is_auth" to auth,
            "is_capture" to capture, "is_refunded" to false, "is_standalone_payment" to true, "is_voided" to voided,
            "order" to mapOf("id" to order), "owner" to 7, "pending" to pending,
            "source_data" to mapOf("pan" to "2346", "sub_type" to "MasterCard", "type" to "card"), "success" to success,
        ),
    )

    @Suppress("UNCHECKED_CAST")
    fun sign(body: Map<String, Any?>): String {
        val o = body["obj"] as Map<String, Any?>
        val order = o["order"] as Map<String, Any?>
        val source = o["source_data"] as Map<String, Any?>
        val text = listOf(
            o["amount_cents"], o["created_at"], o["currency"], o["error_occured"], o["has_parent_transaction"], o["id"], o["integration_id"],
            o["is_3d_secure"], o["is_auth"], o["is_capture"], o["is_refunded"], o["is_standalone_payment"], o["is_voided"], order["id"], o["owner"],
            o["pending"], source["pan"], source["sub_type"], source["type"], o["success"],
        ).joinToString("")
        val mac = Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec("test-paymob-hmac".toByteArray(), "HmacSHA512")) }
        return mac.doFinal(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun send(api: TestApi, body: Map<String, Any?>) = api.post("/api/v1/payments/webhooks/paymob?hmac=${sign(body)}", body)
}
