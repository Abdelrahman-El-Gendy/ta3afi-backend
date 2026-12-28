package com.ta3afi.payments

import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.Clinic
import com.ta3afi.support.FakeGateway
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.PaymobCallbacks.callback
import com.ta3afi.support.PaymobCallbacks.send
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import java.util.UUID
import kotlin.concurrent.thread

class PaymentReviewFixesTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures
    @Autowired lateinit var gateway: FakeGateway
    @Autowired lateinit var webhooks: WebhookService

    private fun Clinic.cash(appointment: UUID, amount: Int, extra: Map<String, Any?> = emptyMap()) =
        api.post("/api/v1/appointments/$appointment/payments/cash", mapOf("amount" to amount) + extra, managerToken)

    private fun Clinic.cashId(appointment: UUID, amount: Int): String {
        val r = cash(appointment, amount)
        assertEquals(201, r.response.status, r.response.contentAsString)
        return api.body(r).get("id").asString()
    }

    private fun Clinic.startOnline(appointment: UUID, amount: Int) =
        api.post("/api/v1/appointments/$appointment/payments/online", mapOf("amount" to amount, "channel" to "QR"), patientToken)

    private fun Clinic.order(appointment: UUID, amount: Int): String {
        val r = startOnline(appointment, amount)
        assertEquals(201, r.response.status, r.response.contentAsString)
        return jdbc.queryForObject("SELECT gateway_order_id FROM payments WHERE id = ?", String::class.java, UUID.fromString(api.body(r).get("paymentId").asString()))!!
    }

    private fun Clinic.policy(value: String) = assertEquals(200, api.put("/api/v1/settings", mapOf("depositRefundPolicy" to value), managerToken).response.status)
    private fun Clinic.cancel(appointment: UUID) = api.post("/api/v1/appointments/$appointment/cancel", null, patientToken)
    private fun Clinic.refund(payment: String) = api.post("/api/v1/payments/$payment/refund", null, managerToken)
    private fun Clinic.refundsDue() = api.body(api.get("/api/v1/payments/refunds-due", managerToken)).get("totalElements").asInt()
    private fun Clinic.refundable(): List<Int> =
        api.body(api.get("/api/v1/payments/refunds-due", managerToken)).get("items").let { items -> (0 until items.size()).map { items.get(it).get("refundable")?.asInt() ?: -1 } }
    private fun Clinic.eventError(order: String): String? =
        jdbc.queryForList("SELECT processing_error FROM payment_webhook_events WHERE payload::text LIKE ?", String::class.java, "%$order%").firstOrNull()

    @Test
    fun `the server calls money paid before the session a deposit, whatever the client says`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        c.cash(a, 100, mapOf("deposit" to false))
        c.order(a, 50)
        assertEquals(listOf("DEPOSIT", "DEPOSIT"), c.jdbc.queryForList("SELECT kind FROM payments WHERE appointment_id = ?", String::class.java, a))
        val later = c.appointment(price = 300)
        c.jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE id = ?", later)
        c.cash(later, 100, mapOf("deposit" to true))
        assertEquals("PARTIAL", c.jdbc.queryForObject("SELECT kind FROM payments WHERE appointment_id = ?", String::class.java, later))
    }

    @Test
    fun `each refund setting decides whether a late cancellation keeps the money`() {
        for ((policy, hours, allowed) in listOf(Triple("ALWAYS", 3L, true), Triple("NEVER", 90L, false), Triple("BEFORE_CUTOFF", 4L, false), Triple("BEFORE_CUTOFF", 91L, true))) {
            val c = Clinic(fx)
            c.policy(policy)
            val a = c.appointment(price = 300, hoursFromNow = hours)
            val paid = c.cashId(a, 300)
            c.cancel(a)
            assertEquals(if (allowed) 201 else 409, c.refund(paid).response.status, "$policy at $hours h")
        }
    }

    @Test
    fun `cancelling an appointment the center had already disrupted refunds the deposit`() {
        val c = Clinic(fx)
        c.policy("NEVER")
        val a = c.appointment(price = 300)
        val paid = c.cashId(a, 100)
        c.jdbc.update("UPDATE appointments SET status = 'REASSIGN_NEEDED' WHERE id = ?", a)
        assertEquals(200, c.cancel(a).response.status)
        assertEquals(1, c.refundsDue())
        assertEquals(201, c.refund(paid).response.status)
    }

    @Test
    fun `a new checkout replaces the open one, and if both are paid the extra is owed back`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val first = c.order(a, 300)
        val second = c.order(a, 300)
        assertEquals(listOf("CANCELLED", "PENDING"), c.jdbc.queryForList("SELECT status FROM payments WHERE appointment_id = ? ORDER BY receipt_no", String::class.java, a))
        send(c.api, callback(second, 30_000))
        send(c.api, callback(first, 30_000))
        assertEquals(600, c.amountPaid(a))
        assertEquals(listOf(300), c.refundable())
        assertEquals(1, c.notifications(c.manager, "REFUND_DUE"))
    }

    @Test
    fun `money above the price is reported to the manager and can be paid back`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val paid = c.cashId(a, 300)
        assertEquals(0, c.refundsDue())
        c.api.put("/api/v1/appointments/$a/price", mapOf("price" to 200), c.managerToken)
        assertEquals(1, c.notifications(c.manager, "REFUND_DUE"))
        assertEquals(1, c.refundsDue())
        val r = c.refund(paid)
        assertEquals(201, r.response.status, r.response.contentAsString)
        assertEquals(100, c.api.body(r).get("amount").asInt())
        assertEquals(200, c.amountPaid(a))
        assertEquals("PAID", c.paymentStatus(a))
        assertEquals(0, c.refundsDue())
    }

    @Test
    fun `an online charge that arrives on top of cash is reported`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 300)
        c.cash(a, 300)
        send(c.api, callback(order, 30_000))
        assertEquals(600, c.amountPaid(a))
        assertEquals(1, c.notifications(c.manager, "REFUND_DUE"))
    }

    @Test
    fun `an event that could not be applied is applied when it is delivered again`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 300)
        c.jdbc.update("UPDATE payments SET gateway_order_id = ? WHERE appointment_id = ?", "not-yet-$order", a)
        val body = callback(order, 30_000)
        send(c.api, body)
        assertEquals("unknown-order", c.eventError(order))
        assertEquals("UNPAID", c.paymentStatus(a))
        c.jdbc.update("UPDATE payments SET gateway_order_id = ? WHERE appointment_id = ?", order, a)
        send(c.api, body)
        assertEquals("PAID", c.paymentStatus(a))
    }

    @Test
    fun `mismatches and a second charge alert the manager`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 100)
        send(c.api, callback(order, 1))
        assertEquals(1, c.notifications(c.manager, "PAYMENT_PROBLEM"))
        send(c.api, callback(order, 10_000, currency = "USD"))
        assertEquals(2, c.notifications(c.manager, "PAYMENT_PROBLEM"))
        send(c.api, callback(order, 10_000))
        send(c.api, callback(order, 10_000))
        assertEquals(3, c.notifications(c.manager, "PAYMENT_PROBLEM"))
        assertEquals(200, c.amountPaid(a))
    }

    @Test
    fun `an authorisation is not a payment and a capture is not a refund`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 100)
        send(c.api, callback(order, 10_000, auth = true))
        assertEquals(0, c.amountPaid(a))
        send(c.api, callback(order, 10_000))
        send(c.api, callback(order, 10_000, child = true, capture = true))
        assertEquals(100, c.amountPaid(a))
    }

    @Test
    fun `pending changes nothing, a failed order can still succeed, and a void or part refund is taken off`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 300)
        send(c.api, callback(order, 30_000, pending = true))
        assertEquals("UNPAID", c.paymentStatus(a))
        send(c.api, callback(order, 30_000, success = false))
        send(c.api, callback(order, 30_000))
        assertEquals("PAID", c.paymentStatus(a))
        send(c.api, callback(order, 10_000, child = true))
        assertEquals(200, c.amountPaid(a))
        send(c.api, callback(order, 20_000, child = true, voided = true))
        assertEquals(0, c.amountPaid(a))
    }

    @Test
    fun `an online payment cannot be refunded in cash`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300, hoursFromNow = 95)
        send(c.api, callback(c.order(a, 100), 10_000))
        val paid = c.jdbc.queryForObject("SELECT id::text FROM payments WHERE appointment_id = ?", String::class.java, a)!!
        c.cancel(a)
        assertEquals("refund-through-gateway", c.api.code(c.refund(paid)))
    }

    @Test
    fun `a cash key reused for something else is refused`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val b = c.appointment(price = 300)
        val key = UUID.randomUUID().toString()
        fun pay(appointment: UUID, amount: Int) = c.api.mvc.perform(
            MockMvcRequestBuilders.post("/api/v1/appointments/$appointment/payments/cash").header("Authorization", "Bearer ${c.managerToken}")
                .header("Idempotency-Key", key).contentType("application/json").content("""{"amount":$amount}"""),
        ).andReturn()
        assertEquals(201, pay(a, 50).response.status)
        assertEquals("idempotency-key-reused", c.api.code(pay(a, 60)))
        assertEquals("idempotency-key-reused", c.api.code(pay(b, 50)))
        assertEquals(0, c.amountPaid(b))
    }

    @Test
    fun `patient and manager see the amount paid, the linked assistant what is due`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        c.cash(a, 100)
        val assistant = fx.assistantFor(c.doctor, c.branch, c.manager)
        fun view(token: String) = c.api.body(c.api.get("/api/v1/appointments/$a", token))
        assertEquals(100, view(c.patientToken).get("amountPaid").asInt())
        assertEquals(100, view(c.managerToken).get("amountPaid").asInt())
        assertEquals(200, view(c.token(assistant)).get("amountDue").asInt())
        assertEquals(null, view(c.token(assistant)).get("price"))
        assertEquals(null, view(c.doctorToken).get("amountPaid"))
        assertEquals(null, view(c.doctorToken).get("amountDue"))
    }

    @Test
    fun `half a geofence is refused and the settings audit keeps before and after`() {
        val c = Clinic(fx)
        assertEquals("geofence-incomplete", c.api.code(c.api.put("/api/v1/settings", mapOf("geofenceLat" to 30.0), c.managerToken)))
        c.api.put("/api/v1/settings", mapOf("gracePeriodMinutes" to 17), c.managerToken)
        val details = c.jdbc.queryForObject("SELECT details::text FROM audit_log WHERE action = 'SETTINGS_CHANGED' AND actor_user_id = ?", String::class.java, c.manager.id)!!
        val json = c.api.body(c.api.get("/api/v1/settings", c.managerToken))
        assertEquals(17, json.get("gracePeriodMinutes").asInt())
        assertEquals(true, Regex("\"before\".*gracePeriodMinutes[\"=: ]+5\\b").containsMatchIn(details) || details.contains("gracePeriodMinutes=5"), details)
        assertEquals(true, details.contains("17"), details)
    }

    @Test
    fun `an unsigned webhook is answered with problem details`() {
        val c = Clinic(fx)
        val r = c.api.post("/api/v1/payments/webhooks/paymob", callback("1", 1))
        assertEquals(401, r.response.status)
        assertEquals("unauthorized", c.api.code(r))
    }

    @Test
    fun `refunding a second charge leaves the session paid`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 300)
        send(c.api, callback(order, 30_000))
        val again = callback(order, 30_000)
        repeat(2) { send(c.api, again) }
        assertEquals(600, c.amountPaid(a))
        assertEquals(1, c.notifications(c.manager, "PAYMENT_PROBLEM"))
        assertEquals(listOf(300), c.refundable())
        send(c.api, callback(order, 30_000, child = true))
        assertEquals(300, c.amountPaid(a))
        assertEquals("PAID", c.paymentStatus(a))
        send(c.api, callback(order, 30_000, child = true))
        assertEquals(0, c.amountPaid(a), "the other charge can be refunded too")
    }

    @Test
    fun `money received after a cancellation is refundable under any setting`() {
        val c = Clinic(fx)
        c.policy("NEVER")
        val a = c.appointment(price = 300)
        val order = c.order(a, 300)
        c.cancel(a)
        send(c.api, callback(order, 30_000))
        assertEquals(listOf(300), c.refundable())
    }

    @Test
    fun `a late payment does not also release the forfeited deposit`() {
        val c = Clinic(fx)
        c.policy("NEVER")
        val a = c.appointment(price = 300)
        val order = c.order(a, 300)
        val forfeited = c.cashId(a, 300)
        c.cancel(a)
        send(c.api, callback(order, 30_000))
        assertEquals(listOf(300), c.refundable())
        assertEquals("refund-not-allowed", c.api.code(c.refund(forfeited)))
    }

    @Test
    fun `neither a refund nor an unfinished payment can be refunded`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        c.order(a, 300)
        val pending = c.jdbc.queryForObject("SELECT id::text FROM payments WHERE appointment_id = ?", String::class.java, a)!!
        val small = c.cashId(a, 60)
        c.cashId(a, 240)
        c.api.put("/api/v1/appointments/$a/price", mapOf("price" to 100), c.managerToken)
        assertEquals(listOf(200), c.refundable())
        assertEquals("refund-not-allowed", c.api.code(c.refund(pending)))
        val r = c.refund(small)
        assertEquals(201, r.response.status, r.response.contentAsString)
        assertEquals("refund-not-allowed", c.api.code(c.refund(c.api.body(r).get("id").asString())))
        assertEquals(240, c.amountPaid(a))
        assertEquals(listOf(140), c.refundable())
    }

    @Test
    fun `a patient moved after the center disrupted the session keeps the right to a refund`() {
        val c = Clinic(fx)
        c.policy("NEVER")
        val slot = fx.slot(c.doctor, 200)
        val a = fx.book(c.patientToken, slot)
        c.api.put("/api/v1/appointments/$a/price", mapOf("price" to 300), c.managerToken)
        val paid = c.cashId(a, 100)
        val day = c.jdbc.queryForObject(
            "SELECT (s.starts_at AT TIME ZONE b.timezone)::date FROM slots s JOIN branches b ON b.id = s.branch_id WHERE s.id = ?", java.time.LocalDate::class.java, slot,
        )!!
        val leave = c.api.body(c.api.post("/api/v1/leave-requests", mapOf("startDate" to day, "endDate" to day, "reason" to "sick"), c.doctorToken)).get("id").asString()
        assertEquals(200, c.api.post("/api/v1/leave-requests/$leave/approve", null, c.managerToken).response.status)
        val moved = c.api.put("/api/v1/appointments/$a/assignment", mapOf("slotId" to fx.slot(fx.doctor(c.branch), 250)), c.managerToken)
        assertEquals(200, moved.response.status, moved.response.contentAsString)
        assertEquals(200, c.cancel(a).response.status)
        assertEquals(listOf(100), c.refundable())
        assertEquals(201, c.refund(paid).response.status)
    }

    @Test
    fun `a callback that beats the saved order id is refused and then applied`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        var early = 0
        gateway.beforeReply = { order ->
            val body = callback(order, 30_000)
            thread { early = send(c.api, body).response.status }.join()
        }
        try {
            c.order(a, 300)
        } finally {
            gateway.beforeReply = null
        }
        assertEquals(409, early, "a non-2xx lets the gateway deliver it again")
        assertEquals("PAID", c.paymentStatus(a))
    }

    @Test
    fun `no amount is shown as due for a cancelled, missed or unpriced session`() {
        val c = Clinic(fx)
        val assistant = c.token(fx.assistantFor(c.doctor, c.branch, c.manager))
        fun due(id: UUID) = c.api.body(c.api.get("/api/v1/appointments/$id", assistant)).get("amountDue")
        assertEquals(null, due(c.appointment(price = 0)))
        val cancelled = c.appointment(price = 300)
        c.cancel(cancelled)
        assertEquals(null, due(cancelled))
        val missed = c.appointment(price = 300)
        c.jdbc.update("UPDATE appointments SET status = 'NO_SHOW' WHERE id = ?", missed)
        assertEquals(null, due(missed))
    }

    @Test
    fun `a deposit paid twice through a replaced checkout is owed back, whichever arrives first`() {
        for (newestFirst in listOf(true, false)) {
            val c = Clinic(fx)
            c.policy("NEVER")
            val a = c.appointment(price = 300)
            val old = c.order(a, 100)
            val new = c.order(a, 100)
            for (order in if (newestFirst) listOf(new, old) else listOf(old, new)) send(c.api, callback(order, 10_000))
            assertEquals(listOf(100), c.refundable(), "newestFirst=$newestFirst")
            assertEquals(1, c.notifications(c.manager, "REFUND_DUE"))
            c.cancel(a)
            assertEquals(listOf(100), c.refundable(), "the duplicate is not forfeited with the deposit")
        }
    }

    @Test
    fun `two deposits made one after the other are not duplicates`() {
        val c = Clinic(fx)
        c.policy("NEVER")
        val a = c.appointment(price = 300)
        send(c.api, callback(c.order(a, 100), 10_000))
        send(c.api, callback(c.order(a, 100), 10_000))
        assertEquals(emptyList<Int>(), c.refundable())
        assertEquals(0, c.notifications(c.manager, "REFUND_DUE"))
        c.cancel(a)
        assertEquals(emptyList<Int>(), c.refundable())
    }

    @Test
    fun `once one of the two is refunded, the other is an ordinary deposit`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val old = c.order(a, 100)
        val new = c.order(a, 100)
        send(c.api, callback(old, 10_000))
        send(c.api, callback(new, 10_000))
        send(c.api, callback(old, 10_000, child = true))
        assertEquals(emptyList<Int>(), c.refundable())
    }

    @Test
    fun `a deposit charged twice on one order is owed back`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 100)
        send(c.api, callback(order, 10_000))
        send(c.api, callback(order, 10_000))
        assertEquals(listOf(100), c.refundable())
    }

    @Test
    fun `the job applies a callback that the replay at checkout missed`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 300)
        c.jdbc.update("UPDATE payments SET gateway_order_id = ? WHERE appointment_id = ?", "late-$order", a)
        send(c.api, callback(order, 30_000))
        c.jdbc.update("UPDATE payments SET gateway_order_id = ? WHERE appointment_id = ?", order, a)
        webhooks.replayUnknownOrders()
        assertEquals("PAID", c.paymentStatus(a))
    }

    @Test
    fun `a gateway refund larger than what is left on one charge is split across them`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 300)
        repeat(2) { send(c.api, callback(order, 30_000)) }
        repeat(2) { send(c.api, callback(order, 20_000, child = true)) }
        val last = callback(order, 20_000, child = true)
        repeat(2) { send(c.api, last) }
        assertEquals(0, c.amountPaid(a))
        send(c.api, callback(order, 100, child = true))
        assertEquals(1, c.jdbc.queryForObject("SELECT count(*) FROM payment_webhook_events WHERE processing_error = 'refund-mismatch' AND payload->>'orderId' = ?", Int::class.java, order))
    }

    @Test
    fun `starting online payments is limited per patient`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        repeat(10) { c.order(a, 300) }
        assertEquals(429, c.startOnline(a, 300).response.status)
    }

    @Test
    fun `a signed field that is not a plain value is unauthorized`() {
        val c = Clinic(fx)
        @Suppress("UNCHECKED_CAST")
        val obj = callback("1", 1).getValue("obj") as Map<String, Any?>
        for (bad in listOf(mapOf("a" to 1), listOf(1))) {
            val r = c.api.post("/api/v1/payments/webhooks/paymob?hmac=00", mapOf("obj" to obj + ("amount_cents" to bad)))
            assertEquals(401, r.response.status, r.response.contentAsString)
        }
    }

    @Test
    fun `a refund delivered again with a different flag is booked once`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 300)
        send(c.api, callback(order, 30_000))
        send(c.api, callback(order, 10_000, txn = 4_000_000_001, child = true))
        val again = send(c.api, callback(order, 10_000, txn = 4_000_000_001, child = true, voided = true))
        assertEquals(200, again.response.status, again.response.contentAsString)
        assertEquals(200, c.amountPaid(a))
    }

    @Test
    fun `a genuine signature reused with shifted fields pays nothing`() {
        val c = Clinic(fx)
        val a = c.appointment(price = 300)
        val order = c.order(a, 100)
        val genuine = callback(order, 10_000, txn = 12345)
        assertEquals(200, send(c.api, genuine).response.status)
        @Suppress("UNCHECKED_CAST")
        val obj = genuine.getValue("obj") as Map<String, Any?>
        val forged = genuine + ("obj" to obj + mapOf("id" to 1234, "integration_id" to 51))
        val r = c.api.post("/api/v1/payments/webhooks/paymob?hmac=${com.ta3afi.support.PaymobCallbacks.sign(genuine)}", forged)
        assertEquals(401, r.response.status, r.response.contentAsString)
        assertEquals(100, c.amountPaid(a))
    }
}
