package com.ta3afi.sessions

import com.ta3afi.booking.BranchClock
import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import com.ta3afi.users.User
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID

class ClinicalFlowTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures
    @Autowired lateinit var clock: BranchClock
    @Autowired lateinit var adherenceJob: AdherenceReminderService

    private val api get() = fx.api
    private var hours = 200L

    /** A booked appointment of [patient] with [doctor], already arrived. */
    private fun arrived(patient: User, doctor: User): UUID {
        val id = fx.book(api.login(patient.email), fx.slot(doctor, hours++))
        fx.jdbc.update("UPDATE appointments SET status = 'ARRIVED', arrived_at = now() WHERE id = ?", id)
        return id
    }

    private fun startSession(doctor: User, appointment: UUID): String {
        val r = api.post("/api/v1/appointments/$appointment/session", null, api.login(doctor.email))
        assertEquals(201, r.response.status, r.response.contentAsString)
        return api.body(r).get("id").asString()
    }

    private fun logged(actor: User, resource: String) = fx.sensitiveReads(actor.id!!, resource)

    @Test
    fun `clinical notes are encrypted, visible only to the treating doctor, and every read is logged`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val otherDoctor = fx.doctor(branch)
        val assistant = fx.assistantFor(doctor, branch, manager)
        val patient = api.user(branch, Role.PATIENT)
        val appointment = arrived(patient, doctor)
        val session = startSession(doctor, appointment)
        assertEquals("IN_PROGRESS", fx.appointmentStatus(appointment))
        assertEquals(session, startSession(doctor, appointment), "starting twice returns the same session")

        val dt = api.login(doctor.email)
        val notes = "Lumbar strain, avoid flexion. Highly confidential."
        val saved = api.put("/api/v1/sessions/$session/notes", mapOf("clinicalNotes" to notes, "managerSummary" to "Back pain session 1"), dt)
        assertEquals(200, saved.response.status)

        // at rest: no plain text, a different ciphertext per write
        val raw = fx.jdbc.queryForObject("SELECT clinical_notes_enc FROM treatment_sessions WHERE id = ?", ByteArray::class.java, UUID.fromString(session))!!
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("Lumbar"))

        // the treating doctor reads it back, and it is logged
        val before = logged(doctor, "TREATMENT_SESSION")
        assertEquals(notes, api.body(api.get("/api/v1/sessions/$session", dt)).get("clinicalNotes").asString())
        assertEquals(before + 1, logged(doctor, "TREATMENT_SESSION"))

        // a manager: summary only, never the notes; logged too
        val mt = api.login(manager.email)
        val asManager = api.body(api.get("/api/v1/sessions/$session", mt))
        assertEquals("Back pain session 1", asManager.get("managerSummary").asString())
        assertNull(asManager.get("clinicalNotes"))
        assertFalse(asManager.toString().contains("Lumbar"))
        assertNull(asManager.get("metrics"), "no complaint, no details")
        assertEquals(1, logged(manager, "TREATMENT_SESSION"))

        // everyone else is refused
        assertEquals(403, api.get("/api/v1/sessions/$session", api.login(otherDoctor.email)).response.status)
        assertEquals(403, api.get("/api/v1/sessions/$session", api.login(assistant.email)).response.status)
        assertEquals(403, api.get("/api/v1/sessions/$session", api.login(patient.email)).response.status)
        assertEquals(404, api.put("/api/v1/sessions/$session/notes", mapOf("clinicalNotes" to "x"), api.login(otherDoctor.email)).response.status, "another doctor cannot even find it to write")
        assertEquals(notes, api.body(api.get("/api/v1/sessions/$session", dt)).get("clinicalNotes").asString(), "the refused write changed nothing")
    }

    @Test
    fun `completing a session finishes the appointment, records metrics and gives a manager details only when a complaint exists`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val patient = api.user(branch, Role.PATIENT)
        val appointment = arrived(patient, doctor)
        val session = startSession(doctor, appointment)
        val dt = api.login(doctor.email)

        val bad = api.post("/api/v1/sessions/$session/complete", mapOf("metrics" to listOf(mapOf("type" to "PAIN_LEVEL", "value" to 11))), dt)
        assertEquals(400, bad.response.status)
        assertEquals("invalid-metric", api.code(bad))
        assertEquals("IN_PROGRESS", fx.appointmentStatus(appointment), "a rejected completion changes nothing")

        val done = api.post(
            "/api/v1/sessions/$session/complete",
            mapOf("managerSummary" to "Improving", "metrics" to listOf(mapOf("type" to "PAIN_LEVEL", "value" to 6, "bodyArea" to "lower back"), mapOf("type" to "RANGE_OF_MOTION", "value" to 70, "unit" to "deg"))), dt,
        )
        assertEquals(200, done.response.status)
        assertEquals("COMPLETED", fx.appointmentStatus(appointment))
        assertEquals(409, api.post("/api/v1/sessions/$session/complete", null, dt).response.status)

        val mt = api.login(manager.email)
        assertNull(api.body(api.get("/api/v1/sessions/$session", mt)).get("metrics"))
        fx.jdbc.update("INSERT INTO complaints (branch_id, appointment_id, patient_id, doctor_id, body) VALUES (?, ?, ?, ?, 'unhappy')", branch.id, appointment, patient.id, doctor.id)
        val withComplaint = api.body(api.get("/api/v1/sessions/$session", mt))
        assertTrue(withComplaint.get("complaintOnFile").asBoolean())
        assertEquals(2, withComplaint.get("metrics").size())
        assertNull(withComplaint.get("clinicalNotes"), "even then the notes stay with the doctor")

        // progress charts: doctor reads and the patient reads their own
        assertEquals(2, api.body(api.get("/api/v1/patients/${patient.id}/metrics", dt)).get("totalElements").asInt())
        assertEquals(1, api.body(api.get("/api/v1/me/metrics?type=PAIN_LEVEL", api.login(patient.email))).get("totalElements").asInt())
    }

    @Test
    fun `the health profile is encrypted and only the patient and a treating doctor can read it`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val stranger = fx.doctor(branch)
        val assistant = fx.assistantFor(doctor, branch, manager)
        val patient = api.user(branch, Role.PATIENT)
        val pt = api.login(patient.email)
        fx.book(pt, fx.slot(doctor, hours++))

        val saved = api.put("/api/v1/patients/me/health-profile", mapOf("allergies" to "penicillin", "pastSurgeries" to "knee 2019", "medications" to "ibuprofen"), pt)
        assertEquals(200, saved.response.status)
        val raw = fx.jdbc.queryForObject("SELECT allergies_enc FROM patient_health_profiles WHERE patient_id = ?", ByteArray::class.java, patient.id)!!
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("penicillin"))
        assertEquals("penicillin", api.body(api.get("/api/v1/patients/me/health-profile", pt)).get("allergies").asString())

        val before = logged(doctor, "HEALTH_PROFILE")
        assertEquals("ibuprofen", api.body(api.get("/api/v1/patients/${patient.id}/health-profile", api.login(doctor.email))).get("medications").asString())
        assertEquals(before + 1, logged(doctor, "HEALTH_PROFILE"))

        assertEquals(403, api.get("/api/v1/patients/${patient.id}/health-profile", api.login(stranger.email)).response.status, "a doctor with no appointment with this patient")
        assertEquals(403, api.get("/api/v1/patients/${patient.id}/health-profile", api.login(manager.email)).response.status)
        assertEquals(403, api.get("/api/v1/patients/${patient.id}/health-profile", api.login(assistant.email)).response.status)
        assertEquals(403, api.get("/api/v1/patients/${patient.id}/health-profile", api.login(api.user(branch, Role.PATIENT).email)).response.status)
        assertEquals(0, logged(stranger, "HEALTH_PROFILE"))
    }

    @Test
    fun `treatment plans, offline-safe completions and the adherence percentage`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val assistant = fx.assistantFor(doctor, branch, manager)
        val patient = api.user(branch, Role.PATIENT)
        val otherPatient = api.user(branch, Role.PATIENT)
        val pt = api.login(patient.email)
        val dt = api.login(doctor.email)
        fx.book(pt, fx.slot(doctor, hours++))

        assertEquals(403, api.post("/api/v1/plans", mapOf("patientId" to otherPatient.id, "title" to "x"), dt).response.status, "no appointment with that patient")
        val created = api.post(
            "/api/v1/plans",
            mapOf(
                "patientId" to patient.id, "title" to "Back rehab", "patientInstructions" to "Ice after exercise", "plannedSessions" to 6,
                "startDate" to clock.today(branch.id!!).minusDays(6).toString(),
                "steps" to listOf(
                    mapOf("stepType" to "EXERCISE", "title" to "Bridge", "sets" to 3, "reps" to 10, "frequencyPerWeek" to 7, "mediaUrl" to "https://cdn.example.com/bridge.mp4"),
                    mapOf("stepType" to "FOLLOW_UP", "title" to "Check-up", "dueDate" to clock.today(branch.id!!).minusDays(1).toString()),
                ),
            ),
            dt,
        )
        assertEquals(201, created.response.status, created.response.contentAsString)
        val plan = api.body(created)
        val planId = plan.get("id").asString()
        val bridge = plan.get("steps").get(0).get("id").asString()
        assertEquals(400, api.post("/api/v1/plans/$planId/steps", mapOf("stepType" to "EXERCISE", "title" to "x", "mediaUrl" to "javascript:alert(1)"), dt).response.status)

        // the patient marks the step done; a retry with the same client UUID changes nothing
        val client = UUID.randomUUID()
        val first = api.post("/api/v1/plan-steps/$bridge/completions", mapOf("clientUuid" to client, "note" to "easy"), pt)
        val retry = api.post("/api/v1/plan-steps/$bridge/completions", mapOf("clientUuid" to client), pt)
        assertEquals(201, first.response.status)
        assertEquals(api.body(first).get("id").asString(), api.body(retry).get("id").asString())
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM step_completions WHERE client_uuid = ?", Int::class.java, client))
        assertEquals(404, api.post("/api/v1/plan-steps/$bridge/completions", mapOf("clientUuid" to UUID.randomUUID()), api.login(otherPatient.email)).response.status)
        // the same UUID sent by someone else is refused, never merged
        assertEquals(404, api.post("/api/v1/plan-steps/$bridge/completions", mapOf("clientUuid" to client), api.login(otherPatient.email)).response.status)

        // 7 days at 7 per week = 7 expected for Bridge, 1 completed; Check-up (due yesterday) expects 1, 0 done: 1 of 8
        val adherence = api.body(api.get("/api/v1/plans/$planId/adherence", dt))
        assertEquals(13, adherence.get("adherencePercent").asInt())
        assertEquals(1, adherence.get("overdueSteps").asInt())
        assertEquals(13, api.body(api.get("/api/v1/plans/$planId", pt)).get("adherencePercent").asInt())

        // views per role
        val asPatient = api.body(api.get("/api/v1/plans/$planId", pt))
        assertEquals("Ice after exercise", asPatient.get("patientInstructions").asString())
        assertEquals(2, asPatient.get("steps").size())
        val asManager = api.body(api.get("/api/v1/plans/$planId", api.login(manager.email)))
        assertNull(asManager.get("steps"), "summary only")
        assertNull(asManager.get("patientInstructions"))
        assertEquals(13, asManager.get("adherencePercent").asInt())
        assertEquals(403, api.get("/api/v1/plans/$planId", api.login(assistant.email)).response.status)
        assertEquals(404, api.get("/api/v1/plans/$planId", api.login(otherPatient.email)).response.status)
        assertEquals(403, api.get("/api/v1/plans/$planId", api.login(fx.doctor(branch).email)).response.status)
        assertEquals(403, api.get("/api/v1/plans", api.login(assistant.email)).response.status)

        // a complaint opens the full plan to the manager
        val appt = fx.jdbc.queryForObject("SELECT id FROM appointments WHERE patient_id = ?", UUID::class.java, patient.id)
        fx.jdbc.update("INSERT INTO complaints (branch_id, appointment_id, patient_id, doctor_id, body) VALUES (?, ?, ?, ?, 'x')", branch.id, appt, patient.id, doctor.id)
        assertEquals(2, api.body(api.get("/api/v1/plans/$planId", api.login(manager.email))).get("steps").size())
        assertTrue(logged(manager, "TREATMENT_PLAN") >= 2, "manager reads are logged")
    }

    @Test
    fun `missed steps remind the patient and the doctor once`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch)
        val patient = api.user(branch, Role.PATIENT)
        val dt = api.login(doctor.email)
        fx.book(api.login(patient.email), fx.slot(doctor, hours++))
        val plan = api.post(
            "/api/v1/plans",
            mapOf("patientId" to patient.id, "title" to "Plan", "steps" to listOf(mapOf("stepType" to "FOLLOW_UP", "title" to "Late", "dueDate" to clock.today(branch.id!!).minusDays(2).toString()))), dt,
        )
        assertEquals(201, plan.response.status)
        adherenceJob.run()
        val count = { u: UUID? -> fx.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'ADHERENCE_MISSED'", Int::class.java, u) }
        assertEquals(1, count(patient.id))
        assertEquals(1, count(doctor.id))
        adherenceJob.run()
        assertEquals(1, count(patient.id), "not again within the day")
    }

    @Test
    fun `patient history spans doctors but notes stay with their author`() {
        val branch = api.newBranch()
        val a = fx.doctor(branch)
        val b = fx.doctor(branch)
        val patient = api.user(branch, Role.PATIENT)
        val s1 = startSession(a, arrived(patient, a))
        val s2 = startSession(b, arrived(patient, b))
        api.put("/api/v1/sessions/$s1/notes", mapOf("clinicalNotes" to "A's private note"), api.login(a.email))
        api.put("/api/v1/sessions/$s2/notes", mapOf("clinicalNotes" to "B's private note"), api.login(b.email))

        val history = api.body(api.get("/api/v1/patients/${patient.id}/history", api.login(a.email)))
        assertEquals(2, history.get("totalElements").asInt())
        assertFalse(history.toString().contains("B's private note"))
        assertTrue(history.toString().contains("A's private note"))
        assertEquals(1, history.get("items").count { it.get("own").asBoolean() })
        assertEquals(403, api.get("/api/v1/patients/${patient.id}/history", api.login(fx.doctor(branch).email)).response.status)
        assertEquals(1, logged(a, "PATIENT_HISTORY"))
    }

    @Test
    fun `a doctor proposes a referral, only a manager decides, and approval can move the appointment`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val from = fx.doctor(branch, "ORTHOPEDIC")
        val to = fx.doctor(branch, "NEUROLOGICAL")
        val patient = api.user(branch, Role.PATIENT)
        val appointment = fx.book(api.login(patient.email), fx.slot(from, hours++))
        val target = fx.slot(to, hours++)
        val ft = api.login(from.email)
        val mt = api.login(manager.email)

        assertEquals(409, api.post("/api/v1/referrals", mapOf("patientId" to patient.id, "toDoctorId" to from.id, "reason" to "self"), ft).response.status)
        assertEquals(403, api.post("/api/v1/referrals", mapOf("patientId" to patient.id, "toSpecialtyId" to 1, "reason" to "r"), api.login(to.email)).response.status, "to is not treating yet")
        val spec = fx.jdbc.queryForObject("SELECT id FROM specialties WHERE code = 'NEUROLOGICAL'", Int::class.java)
        val proposed = api.post("/api/v1/referrals", mapOf("patientId" to patient.id, "toSpecialtyId" to spec, "reason" to "Needs nerve assessment"), ft)
        assertEquals(201, proposed.response.status)
        val id = api.body(proposed).get("id").asString()
        assertEquals(409, api.post("/api/v1/referrals", mapOf("patientId" to patient.id, "toSpecialtyId" to spec, "reason" to "again"), ft).response.status)
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'REFERRAL_PROPOSED'", Int::class.java, manager.id))

        assertEquals(403, api.post("/api/v1/referrals/$id/approve", emptyMap<String, Any>(), ft).response.status)
        assertEquals("doctor-required", api.code(api.post("/api/v1/referrals/$id/approve", emptyMap<String, Any>(), mt)))
        val wrong = fx.doctor(branch, "PEDIATRIC")
        assertEquals("doctor-specialty-mismatch", api.code(api.post("/api/v1/referrals/$id/approve", mapOf("toDoctorId" to wrong.id), mt)))

        val approved = api.post("/api/v1/referrals/$id/approve", mapOf("toDoctorId" to to.id, "appointmentId" to appointment, "slotId" to target, "decisionNote" to "ok"), mt)
        assertEquals(200, approved.response.status, approved.response.contentAsString)
        assertEquals("COMPLETED", api.body(approved).get("status").asString())
        assertEquals(to.id, fx.jdbc.queryForObject("SELECT doctor_id FROM appointments WHERE id = ?", UUID::class.java, appointment))
        assertEquals(409, api.post("/api/v1/referrals/$id/reject", mapOf("decisionNote" to "late"), mt).response.status)
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'REFERRAL_APPROVED' AND entity_id = ?", Int::class.java, id))
        // the receiving doctor now treats the patient
        assertEquals(200, api.get("/api/v1/patients/${patient.id}/health-profile", api.login(to.email)).response.status)
        assertNotNull(api.body(api.get("/api/v1/referrals", api.login(to.email))).get("items").get(0))
    }

    @Test
    fun `doctor stats count sessions and average the ratings`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val patient = api.user(branch, Role.PATIENT)
        val appointment = arrived(patient, doctor)
        val session = startSession(doctor, appointment)
        api.post("/api/v1/sessions/$session/complete", null, api.login(doctor.email))
        fx.jdbc.update("INSERT INTO session_feedback (branch_id, appointment_id, patient_id, doctor_id, rating) VALUES (?, ?, ?, ?, 4)", branch.id, appointment, patient.id, doctor.id)

        val mine = api.body(api.get("/api/v1/doctors/me/stats", api.login(doctor.email)))
        assertEquals(1, mine.get("sessionsCompleted").asInt())
        assertEquals(4.0, mine.get("averageRating").asDouble())
        assertEquals(1, mine.get("ratingsCount").asInt())
        assertEquals(1, api.body(api.get("/api/v1/doctors/${doctor.id}/stats", api.login(manager.email))).get("patientsTreated").asInt())
        assertEquals(403, api.get("/api/v1/doctors/${doctor.id}/stats", api.login(fx.doctor(branch).email)).response.status)
    }
}
