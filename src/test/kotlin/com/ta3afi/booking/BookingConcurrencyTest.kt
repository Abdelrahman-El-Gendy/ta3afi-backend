package com.ta3afi.booking

import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** "Done when": double-booking the same slot concurrently is proven impossible. */
class BookingConcurrencyTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures

    private fun race(tasks: List<() -> Int>): List<Int> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        val ready = CountDownLatch(tasks.size)
        val go = CountDownLatch(1)
        val futures = tasks.map { t -> pool.submit(Callable { ready.countDown(); go.await(); t() }) }
        ready.await()
        go.countDown()
        val statuses = futures.map { it.get() }
        pool.shutdown()
        return statuses
    }

    @Test
    fun `eight patients racing for one slot produce exactly one appointment`() {
        val branch = fx.api.newBranch()
        val doctor = fx.doctor(branch)
        val slot = fx.slot(doctor, 60)
        val tokens = (1..8).map { fx.api.login(fx.api.user(branch, Role.PATIENT).email) }

        val statuses = race(tokens.map { token -> { fx.api.post("/api/v1/appointments", mapOf("slotId" to slot), token).response.status } })

        assertEquals(1, statuses.count { it == 201 }, "statuses: $statuses")
        assertEquals(7, statuses.count { it == 409 }, "statuses: $statuses")
        val live = fx.jdbc.queryForObject(
            "SELECT count(*) FROM appointments WHERE slot_id = ? AND status NOT IN ('CANCELLED','NO_SHOW','REASSIGN_NEEDED')", Int::class.java, slot,
        )
        assertEquals(1, live)
        assertEquals("BOOKED", fx.slotStatus(slot))
    }

    @Test
    fun `the database itself refuses a second live appointment on a slot even if the service were bypassed`() {
        val branch = fx.api.newBranch()
        val doctor = fx.doctor(branch)
        val slot = fx.slot(doctor, 61)
        val p1 = fx.api.user(branch, Role.PATIENT)
        val p2 = fx.api.user(branch, Role.PATIENT)
        val insert = "INSERT INTO appointments (branch_id, patient_id, doctor_id, slot_id, status, booked_via) VALUES (?, ?, ?, ?, 'BOOKED', 'PATIENT_DIRECT')"
        fx.jdbc.update(insert, branch.id, p1.id, doctor.id, slot)
        assertThrows(DataIntegrityViolationException::class.java) { fx.jdbc.update(insert, branch.id, p2.id, doctor.id, slot) }
    }

    @Test
    fun `a retried booking with the same idempotency key creates one appointment`() {
        val branch = fx.api.newBranch()
        val doctor = fx.doctor(branch)
        val slot = fx.slot(doctor, 62)
        val patient = fx.api.user(branch, Role.PATIENT)
        val token = fx.api.login(patient.email)
        val key = UUID.randomUUID().toString()
        fun call() = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/appointments")
            .header("Authorization", "Bearer $token").header("Idempotency-Key", key).contentType("application/json")
            .content("""{"slotId":"$slot"}""")

        val results = race(List(4) { { fx.api.mvc.perform(call()).andReturn().response.status } })

        assertTrue(results.all { it == 201 }, "every retry gets the original result: $results")
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM appointments WHERE patient_id = ?", Int::class.java, patient.id))
    }

    @Test
    fun `the last device cannot be reserved twice at overlapping times`() {
        val branch = fx.api.newBranch()
        val d1 = fx.doctor(branch)
        val d2 = fx.doctor(branch)
        val start = java.time.Instant.now().plus(java.time.Duration.ofHours(63))
        val s1 = fx.slotAt(d1, start)
        val s2 = fx.slotAt(d2, start.plusSeconds(600)) // overlaps the first
        val device = fx.equipment(branch, count = 1)
        val t1 = fx.api.login(fx.api.user(branch, Role.PATIENT).email)
        val t2 = fx.api.login(fx.api.user(branch, Role.PATIENT).email)

        val statuses = race(
            listOf(
                { fx.api.post("/api/v1/appointments", mapOf("slotId" to s1, "equipment" to listOf(mapOf("equipmentId" to device, "quantity" to 1))), t1).response.status },
                { fx.api.post("/api/v1/appointments", mapOf("slotId" to s2, "equipment" to listOf(mapOf("equipmentId" to device, "quantity" to 1))), t2).response.status },
            ),
        )

        assertEquals(listOf(201, 409), statuses.sorted(), "statuses: $statuses")
        assertEquals(1, fx.jdbc.queryForObject("SELECT count(*) FROM appointment_equipment WHERE equipment_id = ?", Int::class.java, device))
    }
}
