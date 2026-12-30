package com.ta3afi.payments

import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.Clinic
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class PaymentFlowTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures

    private fun Clinic.cash(appointment: UUID, amount: Int, token: String = managerToken, extra: Map<String, Any?> = emptyMap()) =
        api.post("/api/v1/appointments/$appointment/payments/cash", mapOf("amount" to amount) + extra, token)

    /** Starts an online payment and returns the gateway order id. */
    private fun Clinic.online(appointment: UUID, amount: Int): String {
        val r = api.post("/api/v1/appointments/$appointment/payments/online", mapOf("amount" to amount, "channel" to "PAYMENT_PAGE"), patientToken)
        assertEquals(201, r.response.status, r.response.contentAsString)
        assertEquals("PENDING", api.body(r).get("status").asString())
        return jdbc.queryForObject("SELECT gateway_order_id FROM payments WHERE id = ?", String::class.java, UUID.fromString(api.body(r).get("paymentId").asString()))!!
    }

    private fun callback(order: String, cents: Long, success: Boolean = true, txn: Long = Math.abs(UUID.randomUUID().leastSignificantBits % 1_000_000_000), child: Boolean = false): Map<String, Any?> =
        mapOf(
            "type" to "TRANSACTION",
            "obj" to mapOf(
                "amount_cents" to cents, "created_at" to "2026-01-01T10:00:00.000000", "currency" to "EGP", "error_occured" to false,
                "has_parent_transaction" to child, "id" to txn, "integration_id" to 1, "is_3d_secure" to true, "is_auth" to false,
                "is_capture" to false, "is_refunded" to false, "is_standalone_payment" to true, "is_voided" to false,
                "order" to mapOf("id" to order), "owner" to 7, "pending" to false,
                "source_data" to mapOf("pan" to "2346", "sub_type" to "MasterCard", "type" to "card"), "success" to success,
            ),
        )

    @Suppress("UNCHECKED_CAST")
    private fun sign(body: Map<String, Any?>): String {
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

    private fun Clinic.webhook(body: Map<String, Any?>, hmac: String = sign(body)) = api.post("/api/v1/payments/webhooks/paymob?hmac=$hmac", body)

    @Test
    fun `cash payments move the appointment from unpaid to partial to paid`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 500)
        assertEquals("UNPAID", c.paymentStatus(a))
        assertEquals(201, c.cash(a, 100, extra = mapOf("deposit" to true)).response.status)
        assertEquals("PARTIAL", c.paymentStatus(a))
        assertEquals(201, c.cash(a, 400).response.status)
        assertEquals("PAID", c.paymentStatus(a))
        assertEquals(500, c.amountPaid(a))
        assertEquals(2, c.jdbc.queryForObject("SELECT count(*) FROM payments WHERE appointment_id = ? AND handled_by = ?", Int::class.java, a, c.manager.id))
    }

    @Test
    fun `cash above the outstanding amount is refused and a retry with the same key records once`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 200)
        assertEquals("amount-exceeds-due", c.api.code(c.cash(a, 201)))
        val key = UUID.randomUUID()
        val path = "/api/v1/appointments/$a/payments/cash"
        repeat(2) {
            val r = c.api.mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                    .header("Authorization", "Bearer ${c.managerToken}").header("Idempotency-Key", key.toString())
                    .contentType("application/json").content("""{"amount":50}"""),
            ).andReturn()
            assertEquals(201, r.response.status, r.response.contentAsString)
        }
        assertEquals(50, c.amountPaid(a))
    }

    @Test
    fun `only the assistant of the treating doctor may take cash, and a patient never`() {
        val c = Clinic(fx)
        val a = c.appointment()
        val mine = fx.assistantFor(c.doctor, c.branch, c.manager)
        val other = fx.assistantFor(fx.doctor(c.branch), c.branch, c.manager)
        assertEquals(403, c.cash(a, 10, c.patientToken).response.status)
        assertEquals(403, c.cash(a, 10, c.doctorToken).response.status)
        assertEquals(404, c.cash(a, 10, c.token(other)).response.status)
        assertEquals(201, c.cash(a, 10, c.token(mine)).response.status)
    }

    @Test
    fun `a forged client-side or unsigned payment done has no effect and only the verified webhook pays`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.online(a, 300)
        assertEquals("UNPAID", c.paymentStatus(a))

        // the client claims success in every way it can
        c.api.post("/api/v1/appointments/$a/payments/online", mapOf("amount" to 300, "channel" to "PAYMENT_PAGE", "status" to "SUCCEEDED"), c.patientToken)
        val body = callback(order, 30_000)
        assertEquals(401, c.webhook(body, "0".repeat(128)).response.status)
        assertEquals(401, c.api.post("/api/v1/payments/webhooks/paymob", body).response.status)
        @Suppress("UNCHECKED_CAST")
        val tampered = body + ("obj" to (body["obj"] as Map<String, Any?>) + ("amount_cents" to 1L))
        assertEquals(401, c.webhook(tampered, sign(body)).response.status)
        assertEquals("UNPAID", c.paymentStatus(a))

        assertEquals(200, c.webhook(body).response.status)
        assertEquals("PAID", c.paymentStatus(a))
    }

    @Test
    fun `a repeated webhook counts once, a later failure never unpays, and no card data is stored`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.online(a, 100)
        val body = callback(order, 10_000)
        repeat(3) { assertEquals(200, c.webhook(body).response.status) }
        assertEquals(100, c.amountPaid(a))
        assertEquals(200, c.webhook(callback(order, 10_000, success = false)).response.status)
        assertEquals(100, c.amountPaid(a))
        assertEquals(0, c.jdbc.queryForObject("SELECT count(*) FROM payment_webhook_events WHERE payload::text ~* 'source_data|sub_type|mastercard|\\mpan\\M'", Int::class.java))
    }

    @Test
    fun `a signed webhook with the wrong amount does not pay`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.online(a, 300)
        assertEquals(200, c.webhook(callback(order, 100)).response.status)
        assertEquals("UNPAID", c.paymentStatus(a))
    }

    @Test
    fun `a signed refund callback lowers the amount paid`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.online(a, 300)
        c.webhook(callback(order, 30_000))
        val refund = callback(order, 30_000, child = true)
        repeat(2) { assertEquals(200, c.webhook(refund).response.status) }
        assertEquals(0, c.amountPaid(a))
        assertEquals("UNPAID", c.paymentStatus(a))
    }

    @Test
    fun `patients see their own receipts and nobody else's`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val paid = c.api.body(c.cash(a, 300)).get("id").asString()
        val receipt = c.api.get("/api/v1/payments/$paid", c.patientToken)
        assertEquals(200, receipt.response.status)
        assertEquals(1, c.api.body(c.api.get("/api/v1/payments", c.patientToken)).get("totalElements").asInt())
        val stranger = c.api.user(c.branch, Role.PATIENT)
        assertEquals(404, c.api.get("/api/v1/payments/$paid", c.token(stranger)).response.status)
        assertEquals(0, c.api.body(c.api.get("/api/v1/payments", c.token(stranger))).get("totalElements").asInt())
        assertEquals(403, c.api.get("/api/v1/payments/$paid", c.doctorToken).response.status)
    }

    @Test
    fun `a late patient cancellation keeps the deposit under the default policy and tells the manager`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300, hoursFromNow = 5)
        val paid = c.api.body(c.cash(a, 100, extra = mapOf("deposit" to true))).get("id").asString()
        c.api.post("/api/v1/appointments/$a/cancel", null, c.patientToken)
        assertEquals("refund-not-allowed", c.api.code(c.api.post("/api/v1/payments/$paid/refund", null, c.managerToken)))
        assertEquals(1, c.notifications(c.manager, "LAST_MINUTE_CANCELLATION"))
    }

    @Test
    fun `a late cancellation by staff also tells the manager and keeps the deposit refundable`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300, hoursFromNow = 5)
        val paid = c.api.body(c.cash(a, 100, extra = mapOf("deposit" to true))).get("id").asString()
        assertEquals(200, c.api.post("/api/v1/appointments/$a/cancel", null, c.managerToken).response.status)
        assertEquals(1, c.notifications(c.manager, "LAST_MINUTE_CANCELLATION"))
        assertEquals(201, c.api.post("/api/v1/payments/$paid/refund", null, c.managerToken).response.status)
    }

    @Test
    fun `an early cancellation by staff is not a last-minute one`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300, hoursFromNow = 80)
        assertEquals(200, c.api.post("/api/v1/appointments/$a/cancel", null, c.managerToken).response.status)
        assertEquals(0, c.notifications(c.manager, "LAST_MINUTE_CANCELLATION"))
    }

    @Test
    fun `clearing an appointment whose start has passed is not a last-minute cancellation`() {
        val c = Clinic(fx)
        val a = c.appointment(hoursFromNow = 6)
        c.jdbc.update("UPDATE slots SET starts_at = now() - interval '2 hours', ends_at = now() - interval '90 minutes' WHERE id = (SELECT slot_id FROM appointments WHERE id = ?)", a)
        assertEquals(200, c.api.post("/api/v1/appointments/$a/cancel", null, c.managerToken).response.status)
        assertEquals(0, c.notifications(c.manager, "LAST_MINUTE_CANCELLATION"))
    }

    @Test
    fun `cancelling an appointment waiting for reassignment is not a last-minute cancellation`() {
        val c = Clinic(fx)
        val a = c.appointment(hoursFromNow = 7)
        val start = c.jdbc.queryForObject("SELECT s.starts_at FROM appointments a JOIN slots s ON s.id = a.slot_id WHERE a.id = ?", java.sql.Timestamp::class.java, a)!!
        val day = start.toInstant().atZone(java.time.ZoneId.of("Africa/Cairo")).toLocalDate()
        assertEquals(201, c.api.post("/api/v1/holidays", mapOf("date" to day.toString(), "name" to "Closed"), c.managerToken).response.status)
        assertEquals("REASSIGN_NEEDED", fx.appointmentStatus(a))
        assertEquals(200, c.api.post("/api/v1/appointments/$a/cancel", null, c.managerToken).response.status)
        assertEquals(0, c.notifications(c.manager, "LAST_MINUTE_CANCELLATION"))
    }

    @Test
    fun `a late cancellation by a permitted assistant tells the manager once`() {
        val c = Clinic(fx)
        val a = c.appointment(hoursFromNow = 8)
        val assistant = fx.assistantFor(c.doctor, c.branch, c.manager)
        fx.grant(assistant, "APPOINTMENT_ASSIGN", c.manager)
        assertEquals(200, c.api.post("/api/v1/appointments/$a/cancel", null, c.token(assistant)).response.status)
        assertEquals(1, c.notifications(c.manager, "LAST_MINUTE_CANCELLATION"))
    }

    @Test
    fun `an early cancellation makes the deposit refundable once`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300, hoursFromNow = 80)
        val paid = c.api.body(c.cash(a, 100, extra = mapOf("deposit" to true))).get("id").asString()
        c.api.post("/api/v1/appointments/$a/cancel", null, c.patientToken)
        assertEquals(1, c.api.body(c.api.get("/api/v1/payments/refunds-due", c.managerToken)).get("totalElements").asInt())
        assertEquals(201, c.api.post("/api/v1/payments/$paid/refund", null, c.managerToken).response.status)
        assertEquals(0, c.amountPaid(a))
        assertEquals("already-refunded", c.api.code(c.api.post("/api/v1/payments/$paid/refund", null, c.managerToken)))
        assertEquals(0, c.notifications(c.manager, "LAST_MINUTE_CANCELLATION"))
    }

    @Test
    fun `the manager changes settings, the change is audited, and other roles cannot read them`() {
        val c = Clinic(fx)
        val body = mapOf("gracePeriodMinutes" to 10, "defaultLateRatePerMinute" to 2, "depositRefundPolicy" to "NEVER", "cancellationCutoffHours" to 12)
        assertEquals(200, c.api.put("/api/v1/settings", body, c.managerToken).response.status)
        assertEquals("NEVER", c.api.body(c.api.get("/api/v1/settings", c.managerToken)).get("depositRefundPolicy").asString())
        assertEquals(1, c.jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'SETTINGS_CHANGED' AND actor_user_id = ?", Int::class.java, c.manager.id))
        assertEquals(403, c.api.get("/api/v1/settings", c.doctorToken).response.status)
        assertEquals(403, c.api.put("/api/v1/settings", body, c.patientToken).response.status)
    }
}
