package com.ta3afi.payments

import com.ta3afi.booking.AppointmentCancelled
import com.ta3afi.booking.CHANGEABLE
import com.ta3afi.common.config.ServerTime
import com.ta3afi.common.audit.AuditDetails
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.page
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.ratelimit.RateLimiter
import com.ta3afi.common.web.PageResponse
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.User
import org.springframework.context.event.EventListener
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Duration
import java.util.Optional
import java.util.UUID

@Service
class PaymentService(
    private val jdbc: JdbcClient,
    private val current: CurrentUserService,
    private val ledger: PaymentLedger,
    private val gateway: PaymentGateway,
    private val tx: TransactionTemplate,
    private val inbox: NotificationInbox,
    private val time: ServerTime,
    private val webhooks: WebhookService,
    private val limiter: RateLimiter,
) {
    @Transactional
    @Audited(action = "APPOINTMENT_PRICE_SET", entityType = "APPOINTMENT", entityId = "#p0")
    fun setPrice(appointmentId: UUID, price: BigDecimal) {
        val me = current.user()
        val bill = ledger.lock(appointmentId).takeIf { it.branchId == me.branchId } ?: throw NotFoundException("appointment")
        if (bill.status == "CANCELLED") throw ConflictException("invalid-appointment-state")
        jdbc.sql("UPDATE appointments SET price = :p WHERE id = :id").param("p", price).param("id", appointmentId).update()
        ledger.recompute(bill)
        AuditDetails.put("fromPrice", bill.price)
        AuditDetails.put("toPrice", price)
    }

    @Transactional
    fun cash(appointmentId: UUID, req: CashPaymentRequest, key: UUID?): PaymentResponse {
        val me = current.user()
        val bill = ledger.lock(appointmentId)
        requireStaffScope(me, bill)
        val amount = req.amount!!
        key?.let { k ->
            byKey(bill.patientId, k)?.let { id ->
                val first = receipt(id)
                if (first.appointmentId != bill.id || first.method != "CASH" || first.amount.compareTo(amount) != 0) throw ConflictException("idempotency-key-reused")
                return first
            }
        }
        requirePayable(bill, amount)
        val id = insert(bill, kind(bill, amount), "CASH", null, amount, "SUCCEEDED", me.id, null, key, me.id)
        ledger.recompute(bill)
        return receipt(id)
    }

    /** The gateway is called outside any database transaction, so a slow gateway never holds the appointment's lock. */
    fun online(appointmentId: UUID, req: OnlinePaymentRequest, key: UUID?): OnlinePaymentResponse {
        val me = current.user()
        val amount = req.amount!!
        limiter.check("online-payment", "account:${me.id}", 10, Duration.ofMinutes(15))
        val (id, currency) = tx.execute {
            val bill = ledger.lock(appointmentId)
            if (bill.patientId != me.id) throw NotFoundException("appointment")
            // A retry never creates a second order: it reports the payment the first request made.
            key?.let { k -> byKey(bill.patientId, k)?.let { throw ConflictException("payment-already-started") } }
            requirePayable(bill, amount)
            // A new checkout replaces an unfinished one. If the old one is paid anyway, the webhook still books it.
            jdbc.sql("UPDATE payments SET status = 'CANCELLED' WHERE appointment_id = :a AND method = 'ONLINE' AND status = 'PENDING'").param("a", bill.id).update()
            insert(bill, kind(bill, amount), "ONLINE", req.channel, amount, "PENDING", null, gateway.name, key, me.id) to bill.currency
        }!!
        val order = try {
            gateway.createOrder(OrderCommand(id, amount, currency, req.channel!!, me.firstName, me.lastName, me.email, me.phone))
        } catch (e: Exception) {
            jdbc.sql("UPDATE payments SET status = 'FAILED', idempotency_key = NULL WHERE id = :id").param("id", id).update()
            throw e
        }
        jdbc.sql("UPDATE payments SET gateway_order_id = :o WHERE id = :id").param("o", order.orderId).param("id", id).update()
        webhooks.replay(order.orderId)
        return OnlinePaymentResponse(id, "PENDING", order.checkoutUrl)
    }

    /** Pays a cash refund out. An online payment is refunded at the gateway, and its webhook records it here. */
    @Transactional
    @Audited(action = "PAYMENT_REFUNDED", entityType = "PAYMENT", entityId = "#p0")
    fun refund(paymentId: UUID): PaymentResponse {
        val me = current.user()
        val appointmentId = jdbc.sql("SELECT appointment_id FROM payments WHERE id = :id AND branch_id = :b")
            .param("id", paymentId).param("b", me.branchId).query(UUID::class.java).optional().orElseThrow { NotFoundException("payment") }
        val bill = ledger.lock(appointmentId)
        val original = receipt(paymentId)
        if (original.kind == "REFUND" || original.status != "SUCCEEDED") throw ConflictException("refund-not-allowed")
        val due = jdbc.sql(
            """SELECT CASE WHEN d.remaining <= 0 THEN NULL WHEN d.owed_in_full THEN d.remaining ELSE GREATEST(LEAST(d.remaining, d.spare), 0) END AS due
               FROM (${refundStateSql("p.appointment_id = :a")}) d WHERE d.id = :id""",
        ).param("a", appointmentId).param("id", paymentId).query { rs, _ -> Optional.ofNullable(rs.getBigDecimal("due")) }.single()
            .orElseThrow { ConflictException("already-refunded") }
        if (due.signum() <= 0) throw ConflictException("refund-not-allowed")
        if (original.method != "CASH") throw ConflictException("refund-through-gateway")
        val id = insert(bill, "REFUND", "CASH", null, due, "SUCCEEDED", me.id, null, null, me.id, refundOf = paymentId)
        ledger.recompute(bill)
        return receipt(id)
    }

    @Transactional(readOnly = true)
    fun refundsDue(pageable: Pageable): PageResponse<PaymentResponse> {
        val me = current.user()
        // Money above the price is shared out newest payment first, so the rows never add up to more than is owed.
        val state = refundStateSql(
            """p.branch_id = :b AND (a.status = 'CANCELLED' OR a.amount_paid > a.price OR a.id IN (
                   SELECT appointment_id FROM payments WHERE branch_id = :b AND method = 'ONLINE' AND kind <> 'REFUND' AND status = 'SUCCEEDED'
                   GROUP BY appointment_id HAVING count(*) > 1))""",
        )
        val from = """payments p JOIN appointments a ON a.id = p.appointment_id JOIN (
                SELECT d.id, CASE WHEN d.owed_in_full THEN d.remaining ELSE LEAST(d.remaining, d.spare - d.newer_others) END AS due FROM ($state) d
            ) x ON x.id = p.id WHERE x.due > 0"""
        return jdbc.page("$COLS, x.due", from, mapOf("b" to me.branchId), "a.cancelled_at, p.receipt_no", pageable) { rs, row ->
            mapper.mapRow(rs, row)!!.copy(refundable = rs.getBigDecimal("due"))
        }
    }

    @Transactional(readOnly = true)
    fun list(pageable: Pageable): PageResponse<PaymentResponse> {
        val me = current.user()
        val own = if (me.role == Role.PATIENT) " AND p.patient_id = :me" else ""
        return jdbc.page(COLS, "payments p WHERE p.branch_id = :b$own", mapOf("b" to me.branchId, "me" to me.id), "p.receipt_no DESC", pageable, mapper)
    }

    @Transactional(readOnly = true)
    fun get(id: UUID): PaymentResponse {
        val me = current.user()
        val scope = when (me.role) {
            Role.PATIENT -> " AND p.patient_id = :me"
            Role.ASSISTANT -> " AND p.appointment_id IN (SELECT a.id FROM appointments a JOIN doctor_assistants da ON da.doctor_id = a.doctor_id WHERE da.assistant_id = :me AND da.unassigned_at IS NULL)"
            else -> ""
        }
        return jdbc.sql("SELECT $COLS FROM payments p WHERE p.id = :id AND p.branch_id = :b$scope")
            .params(mapOf("id" to id, "b" to me.branchId, "me" to me.id)).query(mapper).optional().orElseThrow { NotFoundException("payment") }
    }

    /** Money left on a cancelled appointment that is owed back: tell the managers. */
    @EventListener
    fun onCancelled(event: AppointmentCancelled) {
        val due = jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM payments p JOIN appointments a ON a.id = p.appointment_id LEFT JOIN slots s ON s.id = a.slot_id WHERE a.id = :id AND ${refundableSql()})",
        ).param("id", event.appointmentId).query(Boolean::class.javaObjectType).single()
        if (due) inbox.notifyManagers(event.branchId, "REFUND_DUE", "refund-due", data = mapOf("appointmentId" to event.appointmentId.toString()))
    }

    private fun requireStaffScope(me: User, bill: Bill) {
        if (bill.branchId != me.branchId) throw NotFoundException("appointment")
        if (me.role != Role.ASSISTANT) return
        val linked = jdbc.sql("SELECT EXISTS (SELECT 1 FROM doctor_assistants WHERE assistant_id = :a AND doctor_id = :d AND unassigned_at IS NULL)")
            .param("a", me.id).param("d", bill.doctorId).query(Boolean::class.javaObjectType).single()
        if (!linked) throw NotFoundException("appointment")
    }

    private fun requirePayable(bill: Bill, amount: BigDecimal) {
        if (bill.status == "CANCELLED" || bill.status == "NO_SHOW") throw ConflictException("invalid-appointment-state")
        if (bill.price.signum() == 0) throw ConflictException("price-not-set")
        if (amount > bill.outstanding) throw ConflictException("amount-exceeds-due")
    }

    /** Money paid before the session is a deposit: the server's decision, because the refund policy applies to deposits. */
    private fun kind(bill: Bill, amount: BigDecimal) = when {
        bill.status in CHANGEABLE && bill.startsAt?.isAfter(time.now()) == true -> "DEPOSIT"
        amount.compareTo(bill.price) == 0 -> "FULL"
        else -> "PARTIAL"
    }

    private fun byKey(patientId: UUID, key: UUID): UUID? =
        jdbc.sql("SELECT id FROM payments WHERE patient_id = :p AND idempotency_key = :k").param("p", patientId).param("k", key)
            .query(UUID::class.java).optional().orElse(null)

    private fun insert(
        bill: Bill, kind: String, method: String, channel: String?, amount: BigDecimal, status: String, handledBy: UUID?, gatewayName: String?,
        key: UUID?, actor: UUID?, refundOf: UUID? = null,
    ): UUID =
        jdbc.sql(
            """INSERT INTO payments (branch_id, appointment_id, patient_id, kind, method, channel, amount, currency, status, handled_by, gateway,
                   refund_of_payment_id, idempotency_key, paid_at, created_by)
               VALUES (:b, :a, :p, :kind, :method, :channel, :amount, :cur, :status, :handled, :gateway, :refund, :key,
                   CASE WHEN :status = 'SUCCEEDED' THEN now() END, :actor) RETURNING id""",
        ).param("b", bill.branchId).param("a", bill.id).param("p", bill.patientId).param("kind", kind).param("method", method)
            .param("channel", channel).param("amount", amount).param("cur", bill.currency).param("status", status).param("handled", handledBy)
            .param("gateway", gatewayName).param("refund", refundOf).param("key", key).param("actor", actor).query(UUID::class.java).single()

    private fun receipt(id: UUID): PaymentResponse =
        jdbc.sql("SELECT $COLS FROM payments p WHERE p.id = :id").param("id", id).query(mapper).single()

    private val mapper = RowMapper<PaymentResponse> { rs, _ ->
        PaymentResponse(
            rs.uuid("id")!!, rs.getLong("receipt_no"), rs.uuid("appointment_id")!!, rs.getString("kind"), rs.getString("method"),
            rs.getString("channel"), rs.getBigDecimal("amount"), rs.getString("currency"), rs.getString("status"), rs.uuid("handled_by"),
            rs.uuid("refund_of_payment_id"), rs.instant("paid_at"), rs.instant("created_at"),
        )
    }

    private companion object {
        const val COLS = "p.id, p.receipt_no, p.appointment_id, p.kind, p.method, p.channel, p.amount, p.currency, p.status, p.handled_by, p.refund_of_payment_id, p.paid_at, p.created_at"
    }
}
