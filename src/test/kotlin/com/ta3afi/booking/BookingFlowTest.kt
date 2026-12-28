package com.ta3afi.booking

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
import java.time.Duration
import java.time.Instant
import java.util.UUID

class BookingFlowTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures
    @Autowired lateinit var offers: SlotOfferService
    @Autowired lateinit var push: CapturedPush

    private val api get() = fx.api

    private fun code(r: org.springframework.test.web.servlet.MvcResult) = api.code(r)

    @Test
    fun `a patient books a slot and every role sees exactly what it may`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val assistant = fx.assistantFor(doctor, branch, manager)
        val patient = api.user(branch, Role.PATIENT)
        val other = api.user(branch, Role.PATIENT)
        val device = fx.equipment(branch, "Laser")
        val slot = fx.slot(doctor, 30)
        val pt = api.login(patient.email)

        val booked = api.post(
            "/api/v1/appointments",
            mapOf("slotId" to slot, "conditionDescription" to "left knee swelling", "equipment" to listOf(mapOf("equipmentId" to device, "quantity" to 1))), pt,
        )
        assertEquals(201, booked.response.status)
        val id = api.body(booked).get("id").asString()
        assertEquals("BOOKED", api.body(booked).get("status").asString())
        assertEquals("left knee swelling", api.body(booked).get("conditionDescription").asString(), "the patient sees their own words")
        assertEquals("BOOKED", fx.slotStatus(slot))

        // doctor: detail shows the condition and the read is logged
        val dt = api.login(doctor.email)
        val before = fx.sensitiveReads(doctor.id!!, "APPOINTMENT_CONDITION")
        val asDoctor = api.body(api.get("/api/v1/appointments/$id", dt))
        assertEquals("left knee swelling", asDoctor.get("conditionDescription").asString())
        assertEquals(before + 1, fx.sensitiveReads(doctor.id!!, "APPOINTMENT_CONDITION"))
        // ... but the doctor's list never carries it
        assertNull(api.body(api.get("/api/v1/appointments", dt)).get("items").get(0).get("conditionDescription"))

        // assistant (linked doctor): schedule only: who, when, which device. No condition, no money.
        val asAssistant = api.body(api.get("/api/v1/appointments/$id", api.login(assistant.email)))
        assertNull(asAssistant.get("conditionDescription"))
        assertNull(asAssistant.get("price"))
        assertEquals("Laser", asAssistant.get("equipment").get(0).get("name").asString())
        assertEquals(patient.id.toString(), asAssistant.get("patient").get("id").asString())

        // manager: summary level, no condition text
        val asManager = api.body(api.get("/api/v1/appointments/$id", api.login(manager.email)))
        assertNull(asManager.get("conditionDescription"))
        assertEquals("UNPAID", asManager.get("paymentStatus").asString())

        // another patient and another doctor's assistant cannot even tell it exists
        assertEquals(404, api.get("/api/v1/appointments/$id", api.login(other.email)).response.status)
        val stranger = api.user(branch, Role.ASSISTANT)
        assertEquals(404, api.get("/api/v1/appointments/$id", api.login(stranger.email)).response.status)
        assertEquals(0, api.body(api.get("/api/v1/appointments", api.login(stranger.email))).get("totalElements").asInt())
        // another branch never sees it either
        val outsider = api.user(api.newBranch(), Role.MANAGER)
        assertEquals(404, api.get("/api/v1/appointments/$id", api.login(outsider.email)).response.status)
    }

    @Test
    fun `cancelling frees the slot at once and it can be booked again`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch)
        val slot = fx.slot(doctor, 31)
        val t1 = api.login(api.user(branch, Role.PATIENT).email)
        val t2 = api.login(api.user(branch, Role.PATIENT).email)
        val id = fx.book(t1, slot)
        assertEquals(409, api.post("/api/v1/appointments", mapOf("slotId" to slot), t2).response.status)

        assertEquals(200, api.post("/api/v1/appointments/$id/cancel", mapOf("reason" to "sick"), t1).response.status)
        assertEquals("OPEN", fx.slotStatus(slot))
        assertEquals("CANCELLED", fx.appointmentStatus(UUID.fromString(id.toString())))
        assertEquals(201, api.post("/api/v1/appointments", mapOf("slotId" to slot), t2).response.status)
    }

    @Test
    fun `a patient cannot cancel or confirm someone else's appointment`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch)
        val id = fx.book(api.login(api.user(branch, Role.PATIENT).email), fx.slot(doctor, 32))
        val intruder = api.login(api.user(branch, Role.PATIENT).email)
        assertEquals(404, api.post("/api/v1/appointments/$id/cancel", null, intruder).response.status)
        assertEquals(404, api.post("/api/v1/appointments/$id/confirm", null, intruder).response.status)
    }

    @Test
    fun `a patient cannot hold two appointments at the same time and cannot book the past or another branch`() {
        val branch = api.newBranch()
        val d1 = fx.doctor(branch)
        val d2 = fx.doctor(branch)
        val start = Instant.now().plus(Duration.ofHours(33))
        val a = fx.slotAt(d1, start)
        val b = fx.slotAt(d2, start.plusSeconds(900))
        val past = fx.slotAt(d1, Instant.now().minus(Duration.ofHours(2)))
        val patient = api.login(api.user(branch, Role.PATIENT).email)
        fx.book(patient, a)
        assertEquals("patient-busy", code(api.post("/api/v1/appointments", mapOf("slotId" to b), patient)))
        // the slot is OPEN in the table but already started
        assertEquals("slot-in-past", code(api.post("/api/v1/appointments", mapOf("slotId" to past), api.login(api.user(branch, Role.PATIENT).email))))

        val foreign = api.login(api.user(api.newBranch(), Role.PATIENT).email)
        assertEquals(404, api.post("/api/v1/appointments", mapOf("slotId" to a), foreign).response.status)
    }

    @Test
    fun `broken or fully used equipment blocks the booking`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch)
        val broken = fx.equipment(branch, status = "BROKEN")
        val single = fx.equipment(branch, count = 1)
        val s1 = fx.slot(doctor, 34)
        val s2 = fx.slotAt(fx.doctor(branch), Instant.now().plus(Duration.ofHours(34)).plusSeconds(300))
        val p1 = api.login(api.user(branch, Role.PATIENT).email)
        val p2 = api.login(api.user(branch, Role.PATIENT).email)
        fun need(id: UUID) = listOf(mapOf("equipmentId" to id, "quantity" to 1))

        assertEquals("equipment-unavailable", code(api.post("/api/v1/appointments", mapOf("slotId" to s1, "equipment" to need(broken)), p1)))
        assertEquals(201, api.post("/api/v1/appointments", mapOf("slotId" to s1, "equipment" to need(single)), p1).response.status)
        assertEquals("equipment-busy", code(api.post("/api/v1/appointments", mapOf("slotId" to s2, "equipment" to need(single)), p2)))
        assertEquals("OPEN", fx.slotStatus(s2), "a refused booking leaves the slot untouched")
    }

    @Test
    fun `only managers or granted assistants manage equipment`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val assistant = api.user(branch, Role.ASSISTANT)
        val body = mapOf("name" to "Ultrasound ${UUID.randomUUID()}", "totalCount" to 2)
        val at = api.login(assistant.email)
        assertEquals(403, api.post("/api/v1/equipment", body, at).response.status)
        fx.grant(assistant, "EQUIPMENT_MANAGE", manager)
        val created = api.post("/api/v1/equipment", body, at)
        assertEquals(201, created.response.status)
        assertEquals(409, api.post("/api/v1/equipment", body, api.login(manager.email)).response.status, "names are unique per branch")
        val id = api.body(created).get("id").asString()
        assertEquals(200, api.put("/api/v1/equipment/$id", body + mapOf("status" to "BROKEN"), at).response.status)
    }

    @Test
    fun `a holiday closes the day's slots and moves booked appointments to reassignment`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        // A fixed branch-local hour, so both slots (an hour apart) always fall on the same date.
        val zone = java.time.ZoneId.of("Africa/Cairo")
        val day = java.time.LocalDate.now(zone).plusDays(3)
        val start = day.atTime(10, 0).atZone(zone).toInstant()
        val open = fx.slotAt(doctor, start)
        val booked = fx.slotAt(doctor, start.plusSeconds(3600))
        val patient = api.login(api.user(branch, Role.PATIENT).email)
        val id = fx.book(patient, booked)
        val mt = api.login(manager.email)

        val created = api.post("/api/v1/holidays", mapOf("date" to day.toString(), "name" to "Test holiday"), mt)
        assertEquals(201, created.response.status)
        assertEquals("CLOSED", fx.slotStatus(open))
        assertEquals("CLOSED", fx.slotStatus(booked))
        assertEquals("REASSIGN_NEEDED", fx.appointmentStatus(id))
        assertEquals("slot-not-available", code(api.post("/api/v1/appointments", mapOf("slotId" to open), patient)))
        assertEquals(409, api.post("/api/v1/holidays", mapOf("date" to day.toString(), "name" to "again"), mt).response.status)

        // the patient was told, in-app
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = (SELECT patient_id FROM appointments WHERE id = ?) AND type = 'APPOINTMENT_REASSIGN_NEEDED'", Int::class.java, id))

        // deleting the holiday reopens the slots
        assertEquals(200, api.delete("/api/v1/holidays/${api.body(created).get("id").asString()}", mt).response.status)
        assertEquals("OPEN", fx.slotStatus(open))
    }

    @Test
    fun `a manager reassigns an appointment, a plain doctor cannot, a granted assistant can`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val d1 = fx.doctor(branch)
        val d2 = fx.doctor(branch)
        val s1 = fx.slot(d1, 36)
        val s2 = fx.slot(d2, 37)
        val s3 = fx.slot(d2, 38)
        val patient = api.login(api.user(branch, Role.PATIENT).email)
        val id = fx.book(patient, s1)

        assertEquals(403, api.put("/api/v1/appointments/$id/assignment", mapOf("slotId" to s2), api.login(d1.email)).response.status)
        val moved = api.put("/api/v1/appointments/$id/assignment", mapOf("slotId" to s2), api.login(manager.email))
        assertEquals(200, moved.response.status)
        assertEquals(d2.id.toString(), api.body(moved).get("doctor").get("id").asString())
        assertEquals("OPEN", fx.slotStatus(s1))
        assertEquals("BOOKED", fx.slotStatus(s2))
        assertEquals("same-slot", code(api.put("/api/v1/appointments/$id/assignment", mapOf("slotId" to s2), api.login(manager.email))))

        val assistant = api.user(branch, Role.ASSISTANT)
        fx.grant(assistant, "APPOINTMENT_ASSIGN", manager)
        assertEquals(200, api.put("/api/v1/appointments/$id/assignment", mapOf("slotId" to s3), api.login(assistant.email)).response.status)
    }

    @Test
    fun `a manager books for a patient and the patient is told`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val patient = api.user(branch, Role.PATIENT)
        val slot = fx.slot(doctor, 39)
        val r = api.post("/api/v1/appointments/manager-booking", mapOf("patientId" to patient.id, "slotId" to slot), api.login(manager.email))
        assertEquals(201, r.response.status)
        assertEquals("MANAGER", api.body(r).get("bookedVia").asString())
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'APPOINTMENT_BOOKED_FOR_YOU'", Int::class.java, patient.id))
        // a patient from another branch cannot be booked
        val foreign = api.user(api.newBranch(), Role.PATIENT)
        assertEquals(404, api.post("/api/v1/appointments/manager-booking", mapOf("patientId" to foreign.id, "slotId" to fx.slot(doctor, 40)), api.login(manager.email)).response.status)
    }

    @Test
    fun `a cancelled slot is offered to the waiting list, held for that patient, and passes on when the offer expires`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch)
        val slot = fx.slot(doctor, 41)
        val holder = api.login(api.user(branch, Role.PATIENT).email)
        val waiter1 = api.user(branch, Role.PATIENT)
        val waiter2 = api.user(branch, Role.PATIENT)
        val bystander = api.login(api.user(branch, Role.PATIENT).email)
        val w1 = api.login(waiter1.email)
        val w2 = api.login(waiter2.email)
        val id = fx.book(holder, slot)

        val join1 = api.post("/api/v1/waiting-list", mapOf("doctorId" to doctor.id), w1)
        assertEquals(201, join1.response.status)
        val join2 = api.post("/api/v1/waiting-list", mapOf("doctorId" to doctor.id), w2)
        assertEquals(400, api.post("/api/v1/waiting-list", emptyMap<String, Any>(), w1).response.status, "a doctor or specialty is required")

        api.post("/api/v1/appointments/$id/cancel", null, holder)
        val entry1 = api.body(api.get("/api/v1/waiting-list", w1)).get("items").get(0)
        assertEquals("OFFERED", entry1.get("status").asString(), "the oldest request gets the offer")
        assertEquals("WAITING", api.body(api.get("/api/v1/waiting-list", w2)).get("items").get(0).get("status").asString())
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'WAITLIST_OFFER'", Int::class.java, waiter1.id))

        // held: nobody else can take it, and patients do not even see it in the slot list
        assertEquals("slot-held", code(api.post("/api/v1/appointments", mapOf("slotId" to slot), bystander)))
        val listed = api.body(api.get("/api/v1/doctors/${doctor.id}/slots?from=${Instant.now().plus(Duration.ofHours(40))}&to=${Instant.now().plus(Duration.ofHours(43))}", bystander))
        assertEquals(0, listed.get("totalElements").asInt())

        // the offer expires: it goes to the next one
        fx.jdbc.update("UPDATE waiting_list SET offer_expires_at = now() - interval '1 minute' WHERE id = ?", UUID.fromString(entry1.get("id").asString()))
        assertEquals(1, offers.expireOffers())
        assertEquals("OFFERED", api.body(api.get("/api/v1/waiting-list", w2)).get("items").get(0).get("status").asString())
        assertEquals("EXPIRED", fx.jdbc.queryForObject("SELECT status FROM waiting_list WHERE id = ?", String::class.java, UUID.fromString(entry1.get("id").asString())))
        assertEquals(409, api.post("/api/v1/waiting-list/${entry1.get("id").asString()}/accept", null, w1).response.status)

        val entry2 = api.body(join2).get("id").asString()
        val accepted = api.post("/api/v1/waiting-list/$entry2/accept", null, w2)
        assertEquals(200, accepted.response.status)
        assertEquals("BOOKED", api.body(accepted).get("status").asString())
        assertEquals("BOOKED", fx.jdbc.queryForObject("SELECT status FROM waiting_list WHERE id = ?", String::class.java, UUID.fromString(entry2)))
    }

    @Test
    fun `suggestions rank doctors by matching specialty then availability and never book`() {
        val branch = api.newBranch()
        val ortho = fx.doctor(branch, "ORTHOPEDIC")
        val kids = fx.doctor(branch, "PEDIATRIC")
        fx.slot(kids, 42) // earlier, but the wrong specialty
        val orthoSlot = fx.slot(ortho, 45)
        val patient = api.login(api.user(branch, Role.PATIENT).email)
        val appointmentsBefore = fx.jdbc.queryForObject("SELECT count(*) FROM appointments WHERE branch_id = ?", Int::class.java, branch.id)

        val en = api.body(api.post("/api/v1/booking/suggestions", mapOf("condition" to "My knee hurts when I climb stairs"), patient))
        assertEquals(ortho.id.toString(), en.get("suggestions").get(0).get("doctorId").asString())
        assertEquals("MATCHED_SPECIALTY", en.get("suggestions").get(0).get("matchedBy").asString())
        assertEquals(orthoSlot.toString(), en.get("suggestions").get(0).get("nextSlotId").asString())
        assertEquals(1, en.get("suggestions").size(), "only matching doctors when any match")

        val ar = api.body(api.post("/api/v1/booking/suggestions", mapOf("condition" to "عندي ألم في الركبة"), patient))
        assertEquals(ortho.id.toString(), ar.get("suggestions").get(0).get("doctorId").asString())

        val none = api.body(api.post("/api/v1/booking/suggestions", mapOf("condition" to "something vague"), patient))
        assertEquals("AVAILABILITY", none.get("suggestions").get(0).get("matchedBy").asString())
        assertEquals(kids.id.toString(), none.get("suggestions").get(0).get("doctorId").asString(), "earliest free slot first")

        assertEquals(400, api.post("/api/v1/booking/suggestions", emptyMap<String, Any>(), patient).response.status)
        assertEquals(appointmentsBefore, fx.jdbc.queryForObject("SELECT count(*) FROM appointments WHERE branch_id = ?", Int::class.java, branch.id))
    }

    @Test
    fun `the doctor directory lists only live doctors with their specialties`() {
        val branch = api.newBranch()
        val doctor = fx.doctor(branch, "NEUROLOGICAL")
        val suspended = fx.doctor(branch)
        fx.jdbc.update("UPDATE users SET status = 'SUSPENDED' WHERE id = ?", suspended.id)
        val body = api.body(api.get("/api/v1/doctors", api.login(api.user(branch, Role.PATIENT).email)))
        assertEquals(1, body.get("totalElements").asInt())
        assertEquals(doctor.id.toString(), body.get("items").get(0).get("id").asString())
        assertEquals("NEUROLOGICAL", body.get("items").get(0).get("specialties").get(0).get("code").asString())
        assertFalse(body.toString().contains("email"))
    }

    @Test
    fun `scanning a patient's QR records the arrival and shows the assignment only`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val assistant = api.user(branch, Role.ASSISTANT)
        val patient = api.user(branch, Role.PATIENT)
        val pt = api.login(patient.email)
        val device = fx.equipment(branch, "Shockwave")
        // an appointment starting in a few minutes, today in branch time
        val slot = fx.slotAt(doctor, Instant.now().plus(Duration.ofMinutes(20)))
        val id = fx.book(pt, slot, mapOf("conditionDescription" to "secret", "equipment" to listOf(mapOf("equipmentId" to device, "quantity" to 1))))
        val qr = api.body(api.post("/api/v1/me/qr", null, pt)).get("token").asString()
        val at = api.login(assistant.email)

        assertEquals(403, api.post("/api/v1/qr/arrival", mapOf("token" to qr), pt).response.status, "a patient cannot check anyone in")
        val first = api.post("/api/v1/qr/arrival", mapOf("token" to qr), at)
        assertEquals(200, first.response.status)
        val body = api.body(first)
        assertEquals(doctor.id.toString(), body.get("doctor").get("id").asString())
        assertEquals("Shockwave", body.get("equipment").get(0).get("name").asString())
        assertFalse(body.toString().contains("secret"), "no medical text for the assistant")
        assertEquals("ARRIVED", fx.appointmentStatus(id))
        assertEquals(assistant.id, fx.jdbc.queryForObject("SELECT arrival_recorded_by FROM appointments WHERE id = ?", UUID::class.java, id))
        assertFalse(body.get("alreadyArrived").asBoolean())
        assertTrue(api.body(api.post("/api/v1/qr/arrival", mapOf("token" to qr), at)).get("alreadyArrived").asBoolean(), "scanning twice is harmless")
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM appointment_events WHERE appointment_id = ? AND event_type = 'ARRIVED'", Int::class.java, id))
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'PATIENT_ARRIVED'", Int::class.java, doctor.id))

        // a patient with no appointment today
        val idle = api.login(api.user(branch, Role.PATIENT).email)
        val idleQr = api.body(api.post("/api/v1/me/qr", null, idle)).get("token").asString()
        assertEquals("no-appointment-today", code(api.post("/api/v1/qr/arrival", mapOf("token" to idleQr), api.login(manager.email))))
        assertEquals(404, api.post("/api/v1/qr/arrival", mapOf("token" to "nonsense"), at).response.status)
    }

    @Test
    fun `a doctor schedule generates slots in branch time and a holiday or removal closes them`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val zone = java.time.ZoneId.of("Africa/Cairo")
        val tomorrow = java.time.LocalDate.now(zone).plusDays(1)
        val body = mapOf("weekday" to tomorrow.dayOfWeek.value, "startTime" to "10:00", "endTime" to "12:00", "slotMinutes" to 30)
        val dt = api.login(doctor.email)

        val created = api.post("/api/v1/doctors/${doctor.id}/schedules", body, dt)
        assertEquals(201, created.response.status)
        val starts = fx.jdbc.queryForList("SELECT starts_at FROM slots WHERE doctor_id = ? ORDER BY starts_at", java.sql.Timestamp::class.java, doctor.id)
            .map { it!!.toInstant().atZone(zone) }.filter { it.toLocalDate() == tomorrow }
        assertEquals(listOf("10:00", "10:30", "11:00", "11:30"), starts.map { it.toLocalTime().toString() })

        assertEquals("schedule-overlap", code(api.post("/api/v1/doctors/${doctor.id}/schedules", body + mapOf("startTime" to "11:00", "endTime" to "13:00"), dt)))
        assertEquals(403, api.post("/api/v1/doctors/${doctor.id}/schedules", body, api.login(fx.doctor(branch).email)).response.status, "another doctor cannot edit it")
        assertEquals(400, api.post("/api/v1/doctors/${doctor.id}/schedules", body + mapOf("startTime" to "12:00", "endTime" to "10:00"), api.login(manager.email)).response.status)

        // regenerating is harmless; deleting the schedule closes the future open slots
        assertEquals(0, api.body(api.post("/api/v1/doctors/${doctor.id}/slots/generate?from=$tomorrow&to=$tomorrow", null, api.login(manager.email))).get("created").asInt())
        val scheduleId = api.body(created).get("id").asString()
        assertEquals(200, api.delete("/api/v1/schedules/$scheduleId", dt).response.status)
        assertEquals(0, fx.jdbc.queryForObject("SELECT count(*) FROM slots WHERE doctor_id = ? AND status = 'OPEN'", Int::class.java, doctor.id))
        assertTrue(fx.jdbc.queryForObject("SELECT count(*) FROM slots WHERE doctor_id = ? AND closed_reason = 'SCHEDULE_CHANGE'", Int::class.java, doctor.id)!! >= 4)
    }

    @Test
    fun `generation skips holidays and approved leave`() {
        val branch = api.newBranch()
        val manager = api.user(branch, Role.MANAGER)
        val doctor = fx.doctor(branch)
        val zone = java.time.ZoneId.of("Africa/Cairo")
        val d1 = java.time.LocalDate.now(zone).plusDays(2)
        val d2 = java.time.LocalDate.now(zone).plusDays(3)
        val mt = api.login(manager.email)
        api.post("/api/v1/holidays", mapOf("date" to d1.toString(), "name" to "H"), mt)
        fx.jdbc.update(
            "INSERT INTO leave_requests (branch_id, requester_id, start_date, end_date, status, decided_by, decided_at) VALUES (?, ?, ?, ?, 'APPROVED', ?, now())",
            branch.id, doctor.id, d2, d2, manager.id,
        )
        for (d in listOf(d1, d2, d2.plusDays(1))) {
            api.post("/api/v1/doctors/${doctor.id}/schedules", mapOf("weekday" to d.dayOfWeek.value, "startTime" to "10:00", "endTime" to "11:00", "slotMinutes" to 30), mt)
        }
        val days = fx.jdbc.queryForList("SELECT starts_at FROM slots WHERE doctor_id = ?", java.sql.Timestamp::class.java, doctor.id).map { it!!.toInstant().atZone(zone).toLocalDate() }.toSet()
        assertFalse(d1 in days, "holiday")
        assertFalse(d2 in days, "approved leave")
        assertTrue(d2.plusDays(1) in days)
    }
}
