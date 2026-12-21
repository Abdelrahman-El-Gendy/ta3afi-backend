package com.ta3afi.booking

import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.CapturedPush
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The fully automated reminder chain: reminder, second reminder, UNCONFIRMED surfaced to the manager. No human step. */
class ReminderJobTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures
    @Autowired lateinit var reminders: ReminderService
    @Autowired lateinit var push: CapturedPush

    private fun moveSlot(slot: UUID, from: Duration) {
        val start = Instant.now().plus(from)
        fx.jdbc.update("UPDATE slots SET starts_at = ?, ends_at = ? WHERE id = ?", start.atOffset(java.time.ZoneOffset.UTC), start.plus(Duration.ofMinutes(30)).atOffset(java.time.ZoneOffset.UTC), slot)
    }

    private fun age(appointment: UUID, minutes: Long) =
        fx.jdbc.update("UPDATE appointments SET last_reminder_at = now() - make_interval(mins => ?) WHERE id = ?", minutes.toInt(), appointment)

    private fun reminderCount(id: UUID) = fx.jdbc.queryForObject("SELECT reminder_count FROM appointments WHERE id = ?", Int::class.java, id)
    private fun notifications(user: UUID, type: String) = fx.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = ?", Int::class.java, user, type)

    @Test
    fun `no reply leads to a reminder, a second reminder, then UNCONFIRMED shown to the manager`() {
        val branch = fx.api.newBranch()
        val manager = fx.api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val patient = fx.api.user(branch, Role.PATIENT)
        val slot = fx.slot(doctor, 100)
        val id = fx.book(fx.api.login(patient.email), slot)

        reminders.run()
        assertEquals(0, reminderCount(id), "more than a day away: nothing yet")

        moveSlot(slot, Duration.ofHours(20))
        reminders.run()
        assertEquals(1, reminderCount(id))
        assertEquals(1, notifications(patient.id!!, "APPOINTMENT_REMINDER"))
        reminders.run()
        assertEquals(1, notifications(patient.id!!, "APPOINTMENT_REMINDER"), "running again never sends the same reminder twice")

        moveSlot(slot, Duration.ofHours(5))
        reminders.run()
        assertEquals(1, reminderCount(id), "too soon after the first reminder")
        age(id, 120)
        reminders.run()
        assertEquals(2, reminderCount(id))
        assertEquals(2, notifications(patient.id!!, "APPOINTMENT_REMINDER"))
        assertEquals("BOOKED", fx.appointmentStatus(id))

        moveSlot(slot, Duration.ofHours(1))
        age(id, 120)
        reminders.run()
        assertEquals("UNCONFIRMED", fx.appointmentStatus(id))
        assertEquals(1, notifications(manager.id!!, "APPOINTMENT_UNCONFIRMED"))
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM appointment_events WHERE appointment_id = ? AND event_type = 'MARKED_UNCONFIRMED'", Int::class.java, id))
        reminders.run()
        assertEquals(1, notifications(manager.id!!, "APPOINTMENT_UNCONFIRMED"))

        // the manager sees it in the list; the patient can still confirm
        val unconfirmed = fx.api.body(fx.api.get("/api/v1/appointments?status=UNCONFIRMED", fx.api.login(manager.email)))
        assertTrue(unconfirmed.get("items").any { it.get("id").asString() == id.toString() })
        assertEquals(200, fx.api.post("/api/v1/appointments/$id/confirm", null, fx.api.login(patient.email)).response.status)
        assertEquals("CONFIRMED", fx.appointmentStatus(id))
    }

    @Test
    fun `a confirmed appointment is never reminded again and a pushed reminder carries the confirm and cancel actions`() {
        val branch = fx.api.newBranch()
        val doctor = fx.doctor(branch)
        val patient = fx.api.user(branch, Role.PATIENT)
        val slot = fx.slot(doctor, 101)
        val pt = fx.api.login(patient.email)
        fx.jdbc.update("INSERT INTO device_tokens (user_id, fcm_token, platform, locale) VALUES (?, 'tok-reminder', 'ANDROID', 'en')", patient.id)
        val id = fx.book(pt, slot)
        assertEquals(200, fx.api.post("/api/v1/appointments/$id/confirm", null, pt).response.status)

        moveSlot(slot, Duration.ofHours(3))
        age(id, 600)
        reminders.run()
        assertEquals(0, notifications(patient.id!!, "APPOINTMENT_REMINDER"))
        assertEquals("CONFIRMED", fx.appointmentStatus(id))

        // an unconfirmed one in the same window does push, with the actions in the payload
        val other = fx.api.user(branch, Role.PATIENT)
        fx.jdbc.update("INSERT INTO device_tokens (user_id, fcm_token, platform, locale) VALUES (?, 'tok-reminder-2', 'ANDROID', 'en')", other.id)
        val slot2 = fx.slotAt(doctor, Instant.now().plus(Duration.ofHours(20)))
        fx.book(fx.api.login(other.email), slot2)
        reminders.run()
        val sent = push.sent.last { it.deviceToken == "tok-reminder-2" }
        assertEquals("CONFIRM,CANCEL", sent.data["actions"])
    }
}
