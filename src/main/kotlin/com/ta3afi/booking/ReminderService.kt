package com.ta3afi.booking

import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.uuid
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

data class ReminderRun(val first: Int, val second: Int, val unconfirmed: Int)

/**
 * The automatic appointment follow-up, with no human step:
 *  1. `reminder_lead_hours` before the start (default 24 h): push asking the patient to confirm or cancel.
 *  2. `second_reminder_lead_hours` before the start (default 6 h) and still no reply: a second push.
 *  3. Close to the start (`unconfirmedLeadHours`) and still no reply: status UNCONFIRMED, shown to the managers.
 * Each stage claims its rows with one `UPDATE ... RETURNING`, so a replica or a repeated run cannot send a reminder twice.
 * Lead times come from `branch_settings` when the branch has a row (Phase 4), otherwise the defaults above.
 */
@Service
class ReminderService(
    private val jdbc: JdbcClient,
    private val props: AppProperties,
    private val notifier: BookingNotifier,
    private val events: AppointmentEvents,
) {
    private data class Claimed(val id: UUID, val patientId: UUID, val branchId: UUID, val startsAt: Instant)

    @Transactional
    fun run(): ReminderRun {
        val gap = props.booking.reminderMinGapMinutes
        val first = claim(
            "reminder_count = 0", "reminder_count = 1, last_reminder_at = now()",
            "s.starts_at <= now() + COALESCE((SELECT reminder_lead_hours FROM branch_settings bs WHERE bs.branch_id = a.branch_id), 24) * interval '1 hour'",
        )
        first.forEach { notifier.reminder(it.patientId, it.branchId, it.id, it.startsAt, second = false); events.record(it.id, "REMINDER_SENT", "BOOKED", "BOOKED", null, mapOf("number" to 1)) }

        val second = claim(
            "reminder_count = 1 AND last_reminder_at <= now() - interval '$gap minutes'", "reminder_count = 2, last_reminder_at = now()",
            "s.starts_at <= now() + COALESCE((SELECT second_reminder_lead_hours FROM branch_settings bs WHERE bs.branch_id = a.branch_id), 6) * interval '1 hour'",
        )
        second.forEach { notifier.reminder(it.patientId, it.branchId, it.id, it.startsAt, second = true); events.record(it.id, "REMINDER_SENT", "BOOKED", "BOOKED", null, mapOf("number" to 2)) }

        val unconfirmed = claim(
            "reminder_count = 2 AND last_reminder_at <= now() - interval '$gap minutes'", "status = 'UNCONFIRMED'",
            "s.starts_at <= now() + interval '${props.booking.unconfirmedLeadHours} hours'",
        )
        for (u in unconfirmed) {
            events.record(u.id, "MARKED_UNCONFIRMED", "BOOKED", "UNCONFIRMED", null)
            val name = jdbc.sql("SELECT first_name || ' ' || last_name FROM users WHERE id = :id").param("id", u.patientId).query(String::class.java).single()
            notifier.unconfirmedForManagers(u.branchId, u.id, u.startsAt, name)
        }
        return ReminderRun(first.size, second.size, unconfirmed.size)
    }

    /** Only BOOKED appointments (no answer yet) in the future are claimed; a patient who confirmed is CONFIRMED and never matches. */
    private fun claim(condition: String, set: String, timeCondition: String): List<Claimed> =
        jdbc.sql(
            """UPDATE appointments a SET $set, version = version + 1 FROM slots s
               WHERE s.id = a.slot_id AND a.status = 'BOOKED' AND a.$condition AND s.starts_at > now() AND $timeCondition
               RETURNING a.id, a.patient_id, a.branch_id, s.starts_at""",
        ).query { rs, _ -> Claimed(rs.uuid("id")!!, rs.uuid("patient_id")!!, rs.uuid("branch_id")!!, rs.instant("starts_at")!!) }.list()
}

/** Every scheduled job of the booking feature. All under ShedLock so replicas never run one twice (core rule 5). */
@Component
class BookingJobs(
    private val reminders: ReminderService,
    private val offers: SlotOfferService,
    private val slots: SlotService,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "0 */15 * * * *")
    @SchedulerLock(name = "appointmentReminders", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    fun appointmentReminders() {
        val r = reminders.run()
        if (r.first + r.second + r.unconfirmed > 0) log.info("Reminders sent: first={}, second={}, marked unconfirmed={}", r.first, r.second, r.unconfirmed)
    }

    @Scheduled(cron = "30 * * * * *")
    @SchedulerLock(name = "expireWaitlistOffers", lockAtMostFor = "PT2M", lockAtLeastFor = "PT10S")
    fun expireWaitlistOffers() {
        val n = offers.expireOffers()
        if (n > 0) log.info("Expired {} waiting-list offers", n)
    }

    @Scheduled(cron = "0 10 2 * * *")
    @SchedulerLock(name = "generateSlots", lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
    fun generateSlots() {
        val n = slots.generateForAllDoctors()
        if (n > 0) log.info("Generated {} slots", n)
    }
}
