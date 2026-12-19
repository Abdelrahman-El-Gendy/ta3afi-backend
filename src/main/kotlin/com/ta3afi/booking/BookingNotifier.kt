package com.ta3afi.booking

import com.ta3afi.common.notification.NotificationInbox
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/**
 * Every in-app notification (and its push copy) of the booking feature. Texts live in messages*.properties
 * (`notification.<key>.title/body`), so they follow each recipient's own language. Notifications never carry
 * clinical content: only who and when.
 */
@Component
class BookingNotifier(private val inbox: NotificationInbox, private val clock: BranchClock, private val jdbc: JdbcClient) {

    fun appointmentNeedsReassign(patientId: UUID, branchId: UUID, startsAt: Instant) =
        inbox.notify(patientId, branchId, "APPOINTMENT_REASSIGN_NEEDED", "appointment-reassign-needed", mapOf("when" to clock.format(startsAt, branchId)))

    fun bookedForDoctor(doctorId: UUID, branchId: UUID, appointmentId: UUID, startsAt: Instant, patientName: String) =
        inbox.notify(doctorId, branchId, "APPOINTMENT_BOOKED", "appointment-booked", mapOf("patient" to patientName, "when" to clock.format(startsAt, branchId)), mapOf("appointmentId" to appointmentId.toString()))

    fun bookedForPatient(patientId: UUID, branchId: UUID, appointmentId: UUID, startsAt: Instant) =
        inbox.notify(patientId, branchId, "APPOINTMENT_BOOKED_FOR_YOU", "appointment-booked-for-you", mapOf("when" to clock.format(startsAt, branchId)), mapOf("appointmentId" to appointmentId.toString()))

    fun cancelled(userId: UUID, branchId: UUID, appointmentId: UUID, startsAt: Instant?) =
        inbox.notify(userId, branchId, "APPOINTMENT_CANCELLED", "appointment-cancelled", mapOf("when" to (startsAt?.let { clock.format(it, branchId) } ?: "-")), mapOf("appointmentId" to appointmentId.toString()))

    fun reassigned(userId: UUID, branchId: UUID, appointmentId: UUID, startsAt: Instant) =
        inbox.notify(userId, branchId, "APPOINTMENT_REASSIGNED", "appointment-reassigned", mapOf("when" to clock.format(startsAt, branchId)), mapOf("appointmentId" to appointmentId.toString()))

    /** [second] marks the follow-up reminder; the push asks the patient to confirm or cancel. */
    fun reminder(patientId: UUID, branchId: UUID, appointmentId: UUID, startsAt: Instant, second: Boolean) =
        inbox.notify(
            patientId, branchId, "APPOINTMENT_REMINDER", if (second) "appointment-reminder-2" else "appointment-reminder-1",
            mapOf("when" to clock.format(startsAt, branchId)),
            mapOf("appointmentId" to appointmentId.toString(), "actions" to "CONFIRM,CANCEL"),
        )

    fun unconfirmedForManagers(branchId: UUID, appointmentId: UUID, startsAt: Instant, patientName: String) {
        val managers = jdbc.sql("SELECT id FROM users WHERE branch_id = :b AND role = 'MANAGER' AND status = 'VERIFIED' AND deleted_at IS NULL")
            .param("b", branchId).query(UUID::class.java).list().filterNotNull()
        for (m in managers) {
            inbox.notify(m, branchId, "APPOINTMENT_UNCONFIRMED", "appointment-unconfirmed", mapOf("patient" to patientName, "when" to clock.format(startsAt, branchId)), mapOf("appointmentId" to appointmentId.toString()))
        }
    }

    fun patientArrived(doctorId: UUID, branchId: UUID, appointmentId: UUID, patientName: String) =
        inbox.notify(doctorId, branchId, "PATIENT_ARRIVED", "patient-arrived", mapOf("patient" to patientName), mapOf("appointmentId" to appointmentId.toString()))

    fun waitlistOffer(patientId: UUID, branchId: UUID, waitingId: UUID, slotId: UUID, startsAt: Instant, minutes: Long) =
        inbox.notify(
            patientId, branchId, "WAITLIST_OFFER", "waitlist-offer",
            mapOf("when" to clock.format(startsAt, branchId), "minutes" to minutes.toString()),
            mapOf("waitingListId" to waitingId.toString(), "slotId" to slotId.toString()),
        )

    fun waitlistExpired(patientId: UUID, branchId: UUID) =
        inbox.notify(patientId, branchId, "WAITLIST_EXPIRED", "waitlist-expired")
}
