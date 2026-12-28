package com.ta3afi.dashboard

import com.ta3afi.booking.AppointmentCancelled
import com.ta3afi.booking.BranchClock
import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.settings.SettingsService
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

/** A patient cancelling inside the cut-off leaves a slot hard to fill: tell the managers. */
@Component
class CancellationAlerts(private val settings: SettingsService, private val inbox: NotificationInbox, private val clock: BranchClock) {
    @EventListener
    fun onCancelled(event: AppointmentCancelled) {
        val start = event.startsAt ?: return
        if (event.cancelledBy != event.patientId) return
        val cutoff = Duration.ofHours(settings.of(event.branchId).cancellationCutoffHours.toLong())
        if (Instant.now().isBefore(start.minus(cutoff))) return
        inbox.notifyManagers(
            event.branchId, "LAST_MINUTE_CANCELLATION", "last-minute-cancellation", mapOf("when" to clock.format(start, event.branchId)),
            mapOf("appointmentId" to event.appointmentId.toString()),
        )
    }
}
