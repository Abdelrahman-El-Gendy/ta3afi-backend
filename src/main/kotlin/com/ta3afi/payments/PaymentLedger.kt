package com.ta3afi.payments

import com.ta3afi.common.error.NotFoundException
import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

data class Bill(
    val id: UUID, val branchId: UUID, val patientId: UUID, val doctorId: UUID, val status: String,
    val price: BigDecimal, val amountPaid: BigDecimal, val currency: String, val startsAt: Instant?,
) {
    val outstanding: BigDecimal get() = (price - amountPaid).max(BigDecimal.ZERO)
    val excess: BigDecimal get() = (amountPaid - price).max(BigDecimal.ZERO)
}

/** Design rule 3: every payment change locks the appointment first and recomputes it in the same transaction. */
@Component
class PaymentLedger(private val jdbc: JdbcClient, private val inbox: NotificationInbox) {

    fun lock(appointmentId: UUID): Bill =
        jdbc.sql(
            """SELECT a.id, a.branch_id, a.patient_id, a.doctor_id, a.status, a.price, a.amount_paid, b.currency, s.starts_at
               FROM appointments a JOIN branches b ON b.id = a.branch_id LEFT JOIN slots s ON s.id = a.slot_id WHERE a.id = :id FOR NO KEY UPDATE OF a""",
        ).param("id", appointmentId).query { rs, _ ->
            Bill(
                rs.uuid("id")!!, rs.uuid("branch_id")!!, rs.uuid("patient_id")!!, rs.uuid("doctor_id")!!, rs.getString("status"),
                rs.getBigDecimal("price"), rs.getBigDecimal("amount_paid"), rs.getString("currency"), rs.instant("starts_at"),
            )
        }.optional().orElseThrow { NotFoundException("appointment") }

    /** [before] is the locked bill as it was. Managers hear about money above the price as soon as it grows; true if they did. */
    fun recompute(before: Bill): Boolean {
        val appointmentId = before.id
        jdbc.sql(
            """UPDATE appointments a SET amount_paid = t.paid,
                   payment_status = CASE WHEN t.paid <= 0 THEN 'UNPAID' WHEN t.paid >= a.price THEN 'PAID' ELSE 'PARTIAL' END,
                   version = a.version + 1
               FROM (SELECT GREATEST(COALESCE(SUM(CASE WHEN kind = 'REFUND' THEN -amount ELSE amount END), 0), 0) AS paid
                     FROM payments WHERE appointment_id = :id AND status = 'SUCCEEDED') t
               WHERE a.id = :id""",
        ).param("id", appointmentId).update()
        val grew = lock(appointmentId).excess > before.excess
        if (grew) inbox.notifyManagers(before.branchId, "REFUND_DUE", "refund-due", data = mapOf("appointmentId" to appointmentId.toString()))
        return grew
    }
}
