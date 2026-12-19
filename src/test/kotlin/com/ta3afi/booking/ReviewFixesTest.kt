package com.ta3afi.booking

import com.ta3afi.common.notification.NotificationInbox
import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.CapturedPush
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** Regression tests for the Phase 3 review findings. */
class ReviewFixesTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures
    @Autowired lateinit var inbox: NotificationInbox
    @Autowired lateinit var push: CapturedPush
    @Autowired lateinit var txManager: PlatformTransactionManager

    private val api get() = fx.api
    private var hours = 300L

    private fun sensitiveRows(actor: UUID) = fx.jdbc.queryForObject("SELECT count(*) FROM sensitive_access_log WHERE actor_user_id = ?", Int::class.java, actor)

    @Test
    fun `a doctor with APPOINTMENT_ASSIGN cannot book or move a patient into their own slot, and so never gains medical access`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val other = fx.doctor(branch)
        fx.grant(doctor, "APPOINTMENT_ASSIGN", manager)
        val patient = api.user(branch, Role.PATIENT)
        val dt = api.login(doctor.email)
        val own = fx.slot(doctor, hours++)

        assertEquals(403, api.post("/api/v1/appointments/manager-booking", mapOf("patientId" to patient.id, "slotId" to own), dt).response.status)
        assertEquals(0, fx.jdbc.queryForObject("SELECT count(*) FROM appointments WHERE patient_id = ?", Int::class.java, patient.id))
        assertEquals(403, api.get("/api/v1/patients/${patient.id}/health-profile", dt).response.status)

        val appt = fx.book(api.login(patient.email), fx.slot(other, hours++))
        assertEquals(403, api.put("/api/v1/appointments/$appt/assignment", mapOf("slotId" to own), dt).response.status)
        assertEquals(other.id, fx.jdbc.queryForObject("SELECT doctor_id FROM appointments WHERE id = ?", UUID::class.java, appt))
        assertEquals(403, api.get("/api/v1/patients/${patient.id}/health-profile", dt).response.status)

        // the grant still works for what it is meant for: slots of other doctors
        assertEquals(201, api.post("/api/v1/appointments/manager-booking", mapOf("patientId" to api.user(branch, Role.PATIENT).id, "slotId" to fx.slot(other, hours++)), dt).response.status)
    }

    @Test
    fun `leaving the waiting list while holding an offer passes the slot on`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch)
        val slot = fx.slot(doctor, hours++)
        val holder = api.login(api.user(branch, Role.PATIENT).email)
        val w1 = api.login(api.user(branch, Role.PATIENT).email)
        val w2 = api.login(api.user(branch, Role.PATIENT).email)
        val id = fx.book(holder, slot)
        val first = api.body(api.post("/api/v1/waiting-list", mapOf("doctorId" to doctor.id), w1)).get("id").asString()
        api.post("/api/v1/waiting-list", mapOf("doctorId" to doctor.id), w2)
        api.post("/api/v1/appointments/$id/cancel", null, holder)

        assertEquals(200, api.delete("/api/v1/waiting-list/$first", w1).response.status)
        assertEquals("OFFERED", api.body(api.get("/api/v1/waiting-list", w2)).get("items").get(0).get("status").asString())
        assertEquals(404, api.delete("/api/v1/waiting-list/$first", w1).response.status, "already gone")
    }

    @Test
    fun `accepting an expired offer is refused`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch)
        val holder = api.login(api.user(branch, Role.PATIENT).email)
        val waiter = api.login(api.user(branch, Role.PATIENT).email)
        val id = fx.book(holder, fx.slot(doctor, hours++))
        val entry = api.body(api.post("/api/v1/waiting-list", mapOf("doctorId" to doctor.id), waiter)).get("id").asString()
        api.post("/api/v1/appointments/$id/cancel", null, holder)
        fx.jdbc.update("UPDATE waiting_list SET offer_expires_at = now() - interval '1 minute' WHERE id = ?", UUID.fromString(entry))
        val r = api.post("/api/v1/waiting-list/$entry/accept", null, waiter)
        assertEquals(409, r.response.status)
        assertEquals("offer-expired", api.code(r))
    }

    @Test
    fun `one patient cannot get two overlapping appointments by booking at the same moment`() {
        val branch = api.newBranch()
        val d1 = fx.doctor(branch)
        val d2 = fx.doctor(branch)
        val start = Instant.now().plus(Duration.ofHours(hours++))
        val a = fx.slotAt(d1, start)
        val b = fx.slotAt(d2, start.plusSeconds(600))
        val token = api.login(api.user(branch, Role.PATIENT).email)
        val pool = Executors.newFixedThreadPool(2)
        val go = CountDownLatch(1)
        val results = listOf(a, b).map { s -> pool.submit(Callable { go.await(); api.post("/api/v1/appointments", mapOf("slotId" to s), token).response.status }) }
        go.countDown()
        val statuses = results.map { it.get() }.sorted()
        pool.shutdown()
        assertEquals(listOf(201, 409), statuses)
    }

    @Test
    fun `a manager and a granted user can cancel and get the manager view without the condition text`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val granted = api.user(branch, Role.ASSISTANT)
        fx.grant(granted, "APPOINTMENT_ASSIGN", manager)
        val patient = api.login(api.user(branch, Role.PATIENT).email)
        val a1 = fx.book(patient, fx.slot(doctor, hours++), mapOf("conditionDescription" to "private words"))
        val a2 = fx.book(patient, fx.slot(doctor, hours++), mapOf("conditionDescription" to "private words"))

        val byManager = api.post("/api/v1/appointments/$a1/cancel", mapOf("reason" to "clinic closed"), api.login(manager.email))
        assertEquals(200, byManager.response.status)
        assertEquals("CANCELLED", api.body(byManager).get("status").asString())
        assertFalse(byManager.response.contentAsString.contains("private words"))
        val byGranted = api.post("/api/v1/appointments/$a2/cancel", null, api.login(granted.email))
        assertEquals(200, byGranted.response.status)
        assertFalse(byGranted.response.contentAsString.contains("private words"))
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = (SELECT patient_id FROM appointments WHERE id = ?) AND type = 'APPOINTMENT_CANCELLED' AND data ->> 'appointmentId' = ?", Int::class.java, a1, a1.toString()))
    }

    @Test
    fun `an appointment sent to reassignment by a holiday can be moved to another slot`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val start = Instant.now().plus(Duration.ofHours(hours++ + 100))
        val closing = fx.slotAt(doctor, start)
        val later = fx.slotAt(doctor, start.plus(Duration.ofDays(3)))
        val id = fx.book(api.login(api.user(branch, Role.PATIENT).email), closing)
        val mt = api.login(manager.email)
        val day = start.atZone(java.time.ZoneId.of("Africa/Cairo")).toLocalDate()
        api.post("/api/v1/holidays", mapOf("date" to day.toString(), "name" to "Closed"), mt)
        assertEquals("REASSIGN_NEEDED", fx.appointmentStatus(id))

        val moved = api.put("/api/v1/appointments/$id/assignment", mapOf("slotId" to later), mt)
        assertEquals(200, moved.response.status)
        assertEquals("BOOKED", fx.appointmentStatus(id))
        assertEquals("BOOKED", fx.slotStatus(later))
        assertEquals("CLOSED", fx.slotStatus(closing), "the holiday slot stays closed")
    }

    @Test
    fun `the assistant's list hides price, payment status and condition`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val assistant = fx.assistantFor(doctor, branch, manager)
        val id = fx.book(api.login(api.user(branch, Role.PATIENT).email), fx.slot(doctor, hours++), mapOf("conditionDescription" to "hidden words"))
        fx.jdbc.update("UPDATE appointments SET price = 150, amount_paid = 50, payment_status = 'PARTIAL' WHERE id = ?", id)

        val body = api.body(api.get("/api/v1/appointments", api.login(assistant.email)))
        assertEquals(1, body.get("totalElements").asInt())
        val item = body.get("items").get(0)
        assertNull(item.get("price"))
        assertNull(item.get("paymentStatus"))
        assertNull(item.get("conditionDescription"))
        assertFalse(body.toString().contains("hidden words"))
        // the manager still gets the money fields
        assertEquals("PARTIAL", api.body(api.get("/api/v1/appointments/$id", api.login(manager.email))).get("paymentStatus").asString())
    }

    @Test
    fun `refused reads of sessions, plans, metrics and history leave no sensitive-access row`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch)
        val stranger = fx.doctor(branch)
        val patient = api.user(branch, Role.PATIENT)
        val appt = fx.book(api.login(patient.email), fx.slot(doctor, hours++))
        fx.jdbc.update("UPDATE appointments SET status = 'ARRIVED' WHERE id = ?", appt)
        val dt = api.login(doctor.email)
        val session = api.body(api.post("/api/v1/appointments/$appt/session", null, dt))
        val plan = api.body(api.post("/api/v1/plans", mapOf("patientId" to patient.id, "title" to "P"), dt)).get("id").asString()
        // the write responses carry no clinical notes (notes come back only through the logged read)
        assertNull(session.get("clinicalNotes"))
        val sessionId = session.get("id").asString()
        val updated = api.put("/api/v1/sessions/$sessionId/notes", mapOf("clinicalNotes" to "n"), dt)
        assertNull(api.body(updated).get("clinicalNotes"))
        assertNull(api.body(api.post("/api/v1/sessions/$sessionId/complete", null, dt)).get("clinicalNotes"))

        val st = api.login(stranger.email)
        assertEquals(403, api.get("/api/v1/sessions/$sessionId", st).response.status)
        assertEquals(403, api.get("/api/v1/plans/$plan", st).response.status)
        assertEquals(403, api.get("/api/v1/patients/${patient.id}/metrics", st).response.status)
        assertEquals(403, api.get("/api/v1/patients/${patient.id}/history", st).response.status)
        assertEquals(403, api.get("/api/v1/plans/$plan/adherence", st).response.status)
        assertEquals(0, sensitiveRows(stranger.id!!))
    }

    @Test
    fun `a push is sent only after the transaction commits`() {
        val branch = api.newBranch()
        val user = api.user(branch, Role.PATIENT)
        fx.jdbc.update("INSERT INTO device_tokens (user_id, fcm_token, platform, locale) VALUES (?, 'tok-rollback', 'ANDROID', 'en')", user.id)
        val tx = TransactionTemplate(txManager)
        tx.execute { status ->
            inbox.notify(user.id!!, branch.id!!, "WAITLIST_EXPIRED", "waitlist-expired")
            status.setRollbackOnly()
        }
        assertTrue(push.sent.none { it.deviceToken == "tok-rollback" }, "rolled back: no push")
        assertEquals(0, fx.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ?", Int::class.java, user.id))

        tx.execute { inbox.notify(user.id!!, branch.id!!, "WAITLIST_EXPIRED", "waitlist-expired") }
        assertEquals(1, push.sent.count { it.deviceToken == "tok-rollback" })
    }

    @Test
    fun `the columns the JDBC code relies on exist in the V3 tables`() {
        val expected = mapOf(
            "slots" to listOf("id", "branch_id", "doctor_id", "starts_at", "ends_at", "status", "closed_reason"),
            "appointments" to listOf("id", "branch_id", "patient_id", "doctor_id", "slot_id", "specialty_id", "status", "booked_via", "booked_by", "condition_description", "price", "amount_paid", "payment_status", "confirmed_at", "reminder_count", "last_reminder_at", "arrived_at", "arrival_recorded_by", "cancelled_at", "cancelled_by", "cancel_reason", "idempotency_key", "version", "created_by"),
            "appointment_equipment" to listOf("appointment_id", "equipment_id", "quantity"),
            "appointment_events" to listOf("appointment_id", "event_type", "from_status", "to_status", "actor_id", "details"),
            "equipment" to listOf("id", "branch_id", "name", "description", "total_count", "status", "created_by", "deleted_at"),
            "doctor_schedules" to listOf("id", "branch_id", "doctor_id", "weekday", "start_time", "end_time", "slot_minutes", "valid_from", "valid_to", "created_by", "deleted_at"),
            "branch_holidays" to listOf("id", "branch_id", "holiday_date", "name", "created_by", "deleted_at"),
            "waiting_list" to listOf("id", "branch_id", "patient_id", "doctor_id", "specialty_id", "preferred_from", "preferred_to", "status", "offered_slot_id", "offered_at", "offer_expires_at"),
            "referrals" to listOf("id", "branch_id", "patient_id", "from_doctor_id", "to_doctor_id", "to_specialty_id", "reason", "status", "decided_by", "decided_at", "decision_note", "created_by"),
            "treatment_sessions" to listOf("id", "branch_id", "appointment_id", "patient_id", "doctor_id", "started_at", "ended_at", "clinical_notes_enc", "encryption_key_version", "manager_summary", "created_by"),
            "treatment_plans" to listOf("id", "branch_id", "patient_id", "doctor_id", "title", "status", "start_date", "end_date", "planned_sessions", "patient_instructions", "created_by"),
            "treatment_plan_steps" to listOf("id", "plan_id", "position", "step_type", "title", "instructions", "media_url", "sets", "reps", "frequency_per_week", "due_date", "deleted_at"),
            "step_completions" to listOf("id", "step_id", "patient_id", "completed_at", "note", "client_uuid"),
            "progress_metrics" to listOf("id", "branch_id", "patient_id", "treatment_session_id", "plan_id", "metric_type", "body_area", "value", "unit", "recorded_by", "recorded_at"),
            "patient_health_profiles" to listOf("patient_id", "allergies_enc", "past_surgeries_enc", "medications_enc", "encryption_key_version", "updated_by", "updated_at"),
        )
        for ((table, columns) in expected) {
            val actual = fx.jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = ?", String::class.java, table).toSet()
            assertTrue(actual.containsAll(columns), "$table is missing ${columns - actual}")
        }
    }
}
