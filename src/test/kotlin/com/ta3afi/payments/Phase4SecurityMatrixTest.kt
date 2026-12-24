package com.ta3afi.payments

import com.ta3afi.support.BookingFixtures
import com.ta3afi.support.Clinic
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.users.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** Role-based tests for every Phase 4 endpoint (the gateway webhook is covered by its signature tests). */
class Phase4SecurityMatrixTest : IntegrationTestBase() {
    @Autowired lateinit var fx: BookingFixtures

    private val id = UUID.randomUUID().toString()
    private val manager = setOf("MANAGER")
    private val doctor = setOf("DOCTOR")
    private val patient = setOf("PATIENT")
    private val business = setOf(200, 201, 204, 400, 404, 409, 503)

    private data class Endpoint(val method: String, val path: String, val allowed: Set<String>, val body: Any? = null)

    private val zone = mapOf("method" to "MANUAL_BUTTON")
    private val endpoints = listOf(
        Endpoint("GET", "/api/v1/settings", manager),
        Endpoint("PUT", "/api/v1/settings", manager, mapOf("gracePeriodMinutes" to 5)),
        Endpoint("PUT", "/api/v1/appointments/$id/price", manager, mapOf("price" to 1)),
        Endpoint("POST", "/api/v1/appointments/$id/payments/cash", setOf("MANAGER", "ASSISTANT"), mapOf("amount" to 1)),
        Endpoint("POST", "/api/v1/appointments/$id/payments/online", patient, mapOf("amount" to 1, "channel" to "QR")),
        Endpoint("GET", "/api/v1/payments", setOf("MANAGER", "PATIENT")),
        Endpoint("GET", "/api/v1/payments/refunds-due", manager),
        Endpoint("GET", "/api/v1/payments/$id", setOf("MANAGER", "ASSISTANT", "PATIENT")),
        Endpoint("POST", "/api/v1/payments/$id/refund", manager),
        Endpoint("POST", "/api/v1/attendance/consent", doctor, mapOf("policyVersion" to "1")),
        Endpoint("DELETE", "/api/v1/attendance/consent", doctor),
        Endpoint("POST", "/api/v1/attendance/check-in", doctor, zone),
        Endpoint("POST", "/api/v1/attendance/check-out", doctor, zone),
        Endpoint("GET", "/api/v1/attendance/me", doctor),
        Endpoint("GET", "/api/v1/attendance/zone", doctor),
        Endpoint("GET", "/api/v1/attendance", manager),
        Endpoint("POST", "/api/v1/staff/$id/compensation", manager, mapOf("effectiveFrom" to "2031-01-01")),
        Endpoint("GET", "/api/v1/staff/$id/compensation", manager),
        Endpoint("GET", "/api/v1/penalties", manager),
        Endpoint("POST", "/api/v1/penalties/$id/confirm", manager),
        Endpoint("POST", "/api/v1/penalties/$id/waive", manager),
        Endpoint("POST", "/api/v1/leave-requests", setOf("DOCTOR", "ASSISTANT"), mapOf("startDate" to "2035-01-01", "endDate" to "2035-01-02", "reason" to "r")),
        Endpoint("GET", "/api/v1/leave-requests", setOf("MANAGER", "DOCTOR", "ASSISTANT")),
        Endpoint("POST", "/api/v1/leave-requests/$id/cancel", setOf("DOCTOR", "ASSISTANT")),
        Endpoint("POST", "/api/v1/leave-requests/$id/approve", manager),
        Endpoint("POST", "/api/v1/leave-requests/$id/decline", manager, mapOf("reason" to "no")),
        Endpoint("POST", "/api/v1/appointments/$id/feedback", patient, mapOf("rating" to 3)),
        Endpoint("GET", "/api/v1/complaints", setOf("MANAGER", "DOCTOR")),
        Endpoint("GET", "/api/v1/complaints/$id", setOf("MANAGER", "DOCTOR")),
        Endpoint("PUT", "/api/v1/complaints/$id/status", manager, mapOf("status" to "UNDER_REVIEW")),
        Endpoint("POST", "/api/v1/complaints/$id/notes", manager, mapOf("note" to "n")),
        Endpoint("GET", "/api/v1/dashboard", manager),
        Endpoint("GET", "/api/v1/reports?from=2030-01-01&to=2030-01-31", manager),
    )

    @Test
    fun `no token means 401 on every Phase 4 endpoint`() {
        for (e in endpoints) assertEquals(401, fx.api.call(e.method, e.path, e.body).response.status, "${e.method} ${e.path}")
    }

    @Test
    fun `every role gets exactly the access it should on every Phase 4 endpoint`() {
        val branch = fx.api.newBranch()
        for (role in listOf("PATIENT", "ASSISTANT", "DOCTOR", "MANAGER")) {
            val token = fx.api.login(fx.api.user(branch, Role.valueOf(role)).email)
            for (e in endpoints) {
                val status = fx.api.call(e.method, e.path, e.body, token).response.status
                if (role in e.allowed) assertTrue(status in business, "$role should reach ${e.method} ${e.path} but got $status")
                else assertEquals(403, status, "$role must be denied ${e.method} ${e.path}")
            }
        }
    }

    @Test
    fun `the OpenAPI document lists the Phase 4 paths`() {
        val paths = fx.api.body(fx.api.get("/v3/api-docs")).get("paths")
        for (e in endpoints) {
            val template = e.path.substringBefore('?').split('/')
            val listed = paths.propertyNames().any { p -> p.split('/').let { it.size == template.size && it.zip(template).all { (a, b) -> a.startsWith("{") || a == b } } }
            assertTrue(listed, "missing ${e.path}")
        }
        assertTrue(paths.has("/api/v1/payments/webhooks/paymob"))
    }

    @Test
    fun `two cash payments racing for the last of the balance record only one`() {
        val c = Clinic(fx)
        repeat(5) {
            val a = c.appointment(price = 100)
            val pool = Executors.newFixedThreadPool(2)
            val ready = CountDownLatch(2)
            val statuses = (1..2).map {
                pool.submit<Int> {
                    ready.countDown(); ready.await()
                    c.api.post("/api/v1/appointments/$a/payments/cash", mapOf("amount" to 100), c.managerToken).response.status
                }
            }.map { it.get() }
            pool.shutdown()
            assertEquals(listOf(201, 409), statuses.sorted())
            assertEquals(100, c.amountPaid(a))
        }
    }
}
