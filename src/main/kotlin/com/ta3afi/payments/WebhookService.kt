package com.ta3afi.payments

import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.common.persistence.uuid
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.util.UUID

internal const val UNKNOWN_ORDER = "unknown-order"

/**
 * The only place an online payment's status changes. The caller has verified the signature; here each event is taken
 * once (unique event id) and applied under the appointment's lock. A SUCCEEDED payment is never downgraded.
 */
@Service
class WebhookService(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
    private val ledger: PaymentLedger,
    private val inbox: NotificationInbox,
    private val tx: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private data class Target(val id: UUID, val appointmentId: UUID)

    /** Takes the stored callbacks for [orderId] that arrived before the order id was saved. */
    fun replay(orderId: String) {
        jdbc.sql(
            """SELECT payload::text FROM payment_webhook_events
               WHERE gateway = 'PAYMOB' AND processing_error = :err AND payload->>'orderId' = :o ORDER BY received_at""",
        ).param("err", UNKNOWN_ORDER).param("o", orderId).query(String::class.java).list().filterNotNull().forEach { payload ->
            // The checkout already exists, so a failure here must not fail the request; the gateway was told to retry.
            try {
                tx.execute { apply(json.readValue(payload, GatewayTransaction::class.java)) }
            } catch (e: Exception) {
                log.warn("Replaying a Paymob event for order {} failed: {}", orderId, e.javaClass.simpleName)
            }
        }
    }

    fun replayUnknownOrders() {
        jdbc.sql(
            """SELECT DISTINCT e.payload->>'orderId' FROM payment_webhook_events e
               WHERE e.gateway = 'PAYMOB' AND e.processing_error = :err
                   AND EXISTS (SELECT 1 FROM payments p WHERE p.gateway = 'PAYMOB' AND p.gateway_order_id = e.payload->>'orderId')""",
        ).param("err", UNKNOWN_ORDER).query(String::class.java).list().filterNotNull().forEach(::replay)
    }

    /** Returns why the event could not be applied, or null. */
    @Transactional
    fun apply(t: GatewayTransaction): String? {
        val eventId = "${t.transactionId}:${t.pending}:${t.success}:${t.refunded}:${t.voided}"
        // A delivery that could not be applied before is taken again; one that was applied is not. Only signed, non-card facts are kept.
        val earlier = jdbc.sql("SELECT processing_error FROM payment_webhook_events WHERE gateway = 'PAYMOB' AND event_id = :e FOR UPDATE")
            .param("e", eventId).query { rs, _ -> rs.getString("processing_error") ?: "" }.list().firstOrNull()
        val taken = jdbc.sql(
            """INSERT INTO payment_webhook_events (gateway, event_id, event_type, payload, signature_valid)
               VALUES ('PAYMOB', :e, 'TRANSACTION', CAST(:p AS jsonb), true)
               ON CONFLICT (gateway, event_id) DO UPDATE SET received_at = now() WHERE payment_webhook_events.processing_error IS NOT NULL""",
        ).param("e", eventId).param("p", json.writeValueAsString(t)).update() == 1
        if (!taken) return null
        val error = process(t)
        jdbc.sql("UPDATE payment_webhook_events SET processed_at = now(), processing_error = :err WHERE gateway = 'PAYMOB' AND event_id = :e")
            .param("err", error).param("e", eventId).update()
        if (error != null && error != earlier) alert(t.orderId, error)
        return error
    }

    /** A gateway report that a person has to look at. An unknown order has no branch, so all are told. */
    private fun alert(orderId: String, error: String) {
        log.warn("Paymob event for order {} needs checking: {}", orderId, error)
        val branches = jdbc.sql("SELECT branch_id FROM payments WHERE gateway = 'PAYMOB' AND gateway_order_id = :o").param("o", orderId)
            .query(UUID::class.java).list().ifEmpty { jdbc.sql("SELECT id FROM branches").query(UUID::class.java).list() }
        branches.filterNotNull().forEach { inbox.notifyManagers(it, "PAYMENT_PROBLEM", "payment-problem", data = mapOf("orderId" to orderId, "reason" to error)) }
    }

    private fun process(t: GatewayTransaction): String? {
        val target = jdbc.sql("SELECT id, appointment_id FROM payments WHERE gateway = 'PAYMOB' AND gateway_order_id = :o")
            .param("o", t.orderId).query { rs, _ -> Target(rs.uuid("id")!!, rs.uuid("appointment_id")!!) }.optional().orElse(null)
            ?: return UNKNOWN_ORDER
        if (t.pending) return null
        // The original transaction being marked refunded or voided: the money movement arrives as its own child transaction.
        if (!t.child && (t.refunded || t.voided)) return null
        // Authorise-then-capture is not supported: neither is booked, and a person is told.
        if (t.auth) return "unsupported-authorization"
        if (t.capture) return "unsupported-capture"
        val bill = ledger.lock(target.appointmentId)
        val (status, amount) = jdbc.sql("SELECT status, amount FROM payments WHERE id = :id").param("id", target.id)
            .query { rs, _ -> rs.getString("status") to rs.getBigDecimal("amount") }.single()
        if (t.currency != bill.currency) return "currency-mismatch"
        val received = BigDecimal.valueOf(t.amountCents, 2)
        if (t.child) return refund(t, target, bill, received)

        if (status == "SUCCEEDED") {
            if (t.success) bookSecondCharge(t, bill, received)
            return null
        }
        if (!t.success) {
            jdbc.sql("UPDATE payments SET status = 'FAILED' WHERE id = :id").param("id", target.id).update()
            return null
        }
        if (received.compareTo(amount) != 0) return "amount-mismatch"
        jdbc.sql("UPDATE payments SET status = 'SUCCEEDED', gateway_transaction_id = :t, paid_at = clock_timestamp() WHERE id = :id")
            .param("t", t.transactionId).param("id", target.id).update()
        val told = ledger.recompute(bill)
        val duplicate = jdbc.sql("SELECT EXISTS (SELECT 1 FROM payments p WHERE p.id = :id AND ${duplicateSql()})")
            .param("id", target.id).query(Boolean::class.javaObjectType).single()
        if (!told && (bill.status == "CANCELLED" || duplicate)) {
            inbox.notifyManagers(bill.branchId, "REFUND_DUE", "refund-due", data = mapOf("appointmentId" to bill.id.toString()))
        }
        return null
    }

    /**
     * The order was charged again. The money is held, so it gets its own row, tied to the order by a suffixed order id
     * (the column is unique). A person still has to look at it.
     */
    private fun bookSecondCharge(t: GatewayTransaction, bill: Bill, amount: BigDecimal) {
        if (amount.signum() <= 0) return
        val booked = jdbc.sql(
            """INSERT INTO payments (branch_id, appointment_id, patient_id, kind, method, amount, currency, status, gateway, gateway_order_id,
                   gateway_transaction_id, paid_at)
               VALUES (:b, :a, :p, 'PARTIAL', 'ONLINE', :amount, :cur, 'SUCCEEDED', 'PAYMOB', :o, :t, clock_timestamp())
               ON CONFLICT (gateway, gateway_transaction_id) WHERE gateway_transaction_id IS NOT NULL DO NOTHING""",
        ).param("b", bill.branchId).param("a", bill.id).param("p", bill.patientId).param("amount", amount).param("cur", bill.currency)
            .param("o", "${t.orderId}#${t.transactionId}").param("t", t.transactionId).update() == 1
        if (!booked) return
        ledger.recompute(bill)
        alert(t.orderId, "second-charge")
    }

    /**
     * A refund names its order, not the charge it reverses. It is taken from the newest charge that can cover it (a
     * duplicate is the one usually refunded), or else split across the charges, newest first.
     */
    private fun refund(t: GatewayTransaction, target: Target, bill: Bill, amount: BigDecimal): String? {
        if (!t.success) return null
        // The same transaction can be reported again with another flag, which makes it a new event but not a new refund.
        val booked = jdbc.sql("SELECT EXISTS (SELECT 1 FROM payments WHERE gateway = 'PAYMOB' AND gateway_transaction_id = :t)")
            .param("t", t.transactionId).query(Boolean::class.javaObjectType).single()
        if (booked) return null
        val held = jdbc.sql(
            """SELECT c.id, c.amount - COALESCE((SELECT SUM(r.amount) FROM payments r WHERE r.refund_of_payment_id = c.id AND r.status = 'SUCCEEDED'), 0) AS held
               FROM payments c WHERE c.gateway = 'PAYMOB' AND c.status = 'SUCCEEDED' AND c.kind <> 'REFUND'
                   AND (c.id = :first OR c.gateway_order_id LIKE :again)
               ORDER BY c.receipt_no DESC""",
        ).param("first", target.id).param("again", "${t.orderId}#%").query { rs, _ -> rs.uuid("id")!! to rs.getBigDecimal("held") }.list()
            .filter { it.second.signum() > 0 }
        if (amount.signum() <= 0 || held.sumOf { it.second } < amount) return "refund-mismatch"
        val sources = held.firstOrNull { it.second >= amount }?.let { listOf(it) } ?: held
        var left = amount
        sources.forEachIndexed { index, (charge, available) ->
            if (left.signum() == 0) return@forEachIndexed
            val part = left.min(available)
            left -= part
            jdbc.sql(
                """INSERT INTO payments (branch_id, appointment_id, patient_id, kind, method, amount, currency, status, gateway, gateway_transaction_id, refund_of_payment_id, paid_at)
                   VALUES (:b, :a, :p, 'REFUND', 'ONLINE', :amount, :cur, 'SUCCEEDED', 'PAYMOB', :t, :of, now())""",
            ).param("b", bill.branchId).param("a", bill.id).param("p", bill.patientId).param("amount", part).param("cur", bill.currency)
                // The transaction id is unique, so the further parts of a split refund carry a suffix.
                .param("t", if (index == 0) t.transactionId else "${t.transactionId}#${index + 1}").param("of", charge).update()
        }
        ledger.recompute(bill)
        return null
    }
}

@Component
class WebhookReplayJob(private val webhooks: WebhookService) {
    @Scheduled(cron = "45 */5 * * * *")
    @SchedulerLock(name = "paymentReplay", lockAtMostFor = "PT4M", lockAtLeastFor = "PT30S")
    fun replayUnknownOrders() = webhooks.replayUnknownOrders()
}
