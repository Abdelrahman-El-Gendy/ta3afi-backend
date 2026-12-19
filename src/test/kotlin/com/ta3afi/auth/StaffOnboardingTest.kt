package com.ta3afi.auth

import com.ta3afi.branch.Branch
import com.ta3afi.support.CapturedMail
import com.ta3afi.support.CapturedPush
import com.ta3afi.support.IntegrationTestBase
import com.ta3afi.support.TestApi
import com.ta3afi.users.Role
import com.ta3afi.users.UserStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

class StaffOnboardingTest : IntegrationTestBase() {
    @Autowired lateinit var api: TestApi
    @Autowired lateinit var mail: CapturedMail
    @Autowired lateinit var push: CapturedPush
    @Autowired lateinit var jdbc: JdbcTemplate

    lateinit var branch: Branch
    lateinit var managerEmail: String
    lateinit var manager: String

    @BeforeEach fun setUp() {
        branch = api.newBranch()
        managerEmail = api.user(branch, Role.MANAGER).email
        manager = api.login(managerEmail)
    }

    private fun invite(email: String, role: String, doctorId: String? = null) =
        api.post("/api/v1/invitations", mapOf<String, Any>("email" to email, "role" to role) + (doctorId?.let { mapOf("assignedDoctorId" to it) } ?: emptyMap<String, Any>()), manager)

    private fun staffBody(code: String, email: String, extra: Map<String, Any> = emptyMap()) = mapOf(
        "invitationCode" to code, "email" to email, "password" to TestApi.PASSWORD, "firstName" to "Omar", "lastName" to "Hassan",
        "seniority" to "SENIOR", "shiftStart" to "09:00:00", "shiftEnd" to "17:00:00", "joinDate" to "2026-01-10",
    ) + extra

    private fun specialtyIds(): List<Short> = jdbc.query("SELECT id FROM specialties ORDER BY id LIMIT 2") { rs, _ -> rs.getShort(1) }

    /** Full flow for one doctor; returns (userId, email). */
    private fun onboardDoctor(): Pair<String, String> {
        val email = "dr-${UUID.randomUUID()}@example.com"
        val inv = invite(email, "DOCTOR")
        assertEquals(201, inv.response.status)
        val code = api.body(inv).get("code").asString()
        val ids = specialtyIds()
        val signup = api.post("/api/v1/auth/signup/staff", staffBody(code, email, mapOf("specialtyIds" to ids, "primarySpecialtyId" to ids[1])))
        assertEquals(201, signup.response.status)
        val userId = api.body(signup).get("userId").asString()
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM doctor_specialties WHERE doctor_id = ?::uuid AND is_primary AND specialty_id = ?", Long::class.java, userId, ids[1]))
        assertEquals(204, approveAndVerify(userId, email))
        return userId to email
    }

    private fun approveAndVerify(userId: String, email: String): Int {
        assertEquals(200, api.post("/api/v1/approvals/$userId/approve", token = manager).response.status)
        val otp = mail.extract(email, "otp=([A-Z0-9]{8})")!!
        return api.post("/api/v1/auth/verify-otp", mapOf("email" to email, "otp" to otp)).response.status
    }

    @Test
    fun `doctor invitation, signup, approval, email link OTP, then login`() {
        val email = "dr-${UUID.randomUUID()}@example.com"
        val inv = invite(email, "DOCTOR")
        val code = api.body(inv).get("code").asString()
        // only the hash is stored
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM invitations WHERE code_hash = ?", Long::class.java, code))
        assertTrue(mail.extract(email, "code: (\\S+)") == code)

        // wrong email, bad code, missing specialties are all rejected
        assertEquals("invitation-invalid", api.code(api.post("/api/v1/auth/signup/staff", staffBody(code, "other-${UUID.randomUUID()}@example.com", mapOf("specialtyIds" to specialtyIds())))))
        assertEquals("invitation-invalid", api.code(api.post("/api/v1/auth/signup/staff", staffBody("NOPE00000000", email, mapOf("specialtyIds" to specialtyIds())))))
        assertEquals("invalid-specialty", api.code(api.post("/api/v1/auth/signup/staff", staffBody(code, email))))

        val signup = api.post("/api/v1/auth/signup/staff", staffBody(code, email, mapOf("specialtyIds" to specialtyIds())))
        assertEquals(201, signup.response.status)
        val userId = api.body(signup).get("userId").asString()
        assertEquals("PENDING", api.body(signup).get("status").asString())
        assertEquals("DOCTOR", jdbc.queryForObject("SELECT role FROM users WHERE id = ?::uuid", String::class.java, userId))

        // the code is single use
        assertEquals("invitation-invalid", api.code(api.post("/api/v1/auth/signup/staff", staffBody(code, email, mapOf("specialtyIds" to specialtyIds())))))
        // the manager was notified
        assertTrue(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE type = 'APPROVAL_REQUEST' AND data->>'userId' = ?", Long::class.java, userId)!! >= 1)
        // not approved yet: no login, no OTP email
        assertEquals("account-not-active", api.code(api.post("/api/v1/auth/login", mapOf("email" to email, "password" to TestApi.PASSWORD))))
        assertEquals(null, mail.extract(email, "otp=([A-Z0-9]{8})"))

        val pending = api.body(api.get("/api/v1/approvals", manager))
        assertTrue(pending.get("items").any { it.get("id").asString() == userId })

        assertEquals(204, approveAndVerify(userId, email))
        assertEquals(200, api.post("/api/v1/auth/login", mapOf("email" to email, "password" to TestApi.PASSWORD)).response.status)
        // approving twice is a conflict
        assertEquals(409, api.post("/api/v1/approvals/$userId/approve", token = manager).response.status)
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? AND action = 'USER_APPROVED'", Long::class.java, userId))
    }

    @Test
    fun `decline needs a reason and blocks the account`() {
        val email = "dr-${UUID.randomUUID()}@example.com"
        val code = api.body(invite(email, "DOCTOR")).get("code").asString()
        val userId = api.body(api.post("/api/v1/auth/signup/staff", staffBody(code, email, mapOf("specialtyIds" to specialtyIds())))).get("userId").asString()
        assertEquals(400, api.post("/api/v1/approvals/$userId/decline", mapOf("reason" to " "), manager).response.status)
        assertEquals(200, api.post("/api/v1/approvals/$userId/decline", mapOf("reason" to "Missing licence"), manager).response.status)
        assertTrue(mail.extract(email, "Reason: (.+)") == "Missing licence")
        assertEquals("account-not-active", api.code(api.post("/api/v1/auth/login", mapOf("email" to email, "password" to TestApi.PASSWORD))))
        assertEquals(409, api.post("/api/v1/approvals/$userId/approve", token = manager).response.status)
    }

    @Test
    fun `revoked and expired invitations cannot be used and a used one cannot be revoked`() {
        val email = "dr-${UUID.randomUUID()}@example.com"
        val inv = api.body(invite(email, "DOCTOR"))
        assertEquals(409, invite(email, "DOCTOR").response.status) // one open invitation per email
        assertEquals(200, api.delete("/api/v1/invitations/${inv.get("invitation").get("id").asString()}", manager).response.status)
        assertEquals("invitation-invalid", api.code(api.post("/api/v1/auth/signup/staff", staffBody(inv.get("code").asString(), email, mapOf("specialtyIds" to specialtyIds())))))

        val email2 = "dr-${UUID.randomUUID()}@example.com"
        val inv2 = api.body(invite(email2, "DOCTOR"))
        jdbc.update("UPDATE invitations SET expires_at = now() - interval '1 minute' WHERE id = ?::uuid", inv2.get("invitation").get("id").asString())
        assertEquals("invitation-invalid", api.code(api.post("/api/v1/auth/signup/staff", staffBody(inv2.get("code").asString(), email2, mapOf("specialtyIds" to specialtyIds())))))
    }

    @Test
    fun `assistant invited for a doctor is linked on approval, one assistant per doctor`() {
        val (doctorId, _) = onboardDoctor()
        val email = "as-${UUID.randomUUID()}@example.com"
        val code = api.body(invite(email, "ASSISTANT", doctorId)).get("code").asString()
        val signup = api.post("/api/v1/auth/signup/staff", staffBody(code, email))
        assertEquals(201, signup.response.status)
        val assistantId = api.body(signup).get("userId").asString()
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM doctor_assistants WHERE assistant_id = ?::uuid", Long::class.java, assistantId))
        assertEquals(204, approveAndVerify(assistantId, email))
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM doctor_assistants WHERE doctor_id = ?::uuid AND assistant_id = ?::uuid AND unassigned_at IS NULL", Long::class.java, doctorId, assistantId))

        // the doctor now has an assistant: a second invitation for that doctor and a manual link are refused
        assertEquals("doctor-has-assistant", api.code(invite("as2-${UUID.randomUUID()}@example.com", "ASSISTANT", doctorId)))
        val other = api.user(branch, Role.ASSISTANT)
        assertEquals("doctor-has-assistant", api.code(api.put("/api/v1/doctors/$doctorId/assistant", mapOf("assistantId" to other.id.toString()), manager)))

        // unlink, then the doctor picks an assistant themselves
        assertEquals(204, api.delete("/api/v1/assistants/$assistantId/link", manager).response.status)
        val doctorToken = api.login(jdbc.queryForObject("SELECT email FROM users WHERE id = ?::uuid", String::class.java, doctorId)!!)
        val chosen = api.put("/api/v1/doctors/me/assistant", mapOf("assistantId" to other.id.toString()), doctorToken)
        assertEquals(200, chosen.response.status)
        assertTrue(api.body(chosen).get("chosenByDoctor").asBoolean())
    }

    @Test
    fun `invitation role validation`() {
        assertEquals(400, invite("x-${UUID.randomUUID()}@example.com", "MANAGER").response.status)
        assertEquals(400, invite("x-${UUID.randomUUID()}@example.com", "PATIENT").response.status)
        val taken = api.user(branch, Role.PATIENT)
        assertEquals("email-taken", api.code(invite(taken.email, "DOCTOR")))
        assertEquals(UserStatus.VERIFIED, taken.status)
    }

    @Test
    fun `the specialty list is public and lists only active specialties`() {
        val list = api.body(api.get("/api/v1/specialties"))
        assertTrue(list.size() >= 1)
        assertEquals(jdbc.queryForObject("SELECT count(*) FROM specialties WHERE is_active", Long::class.java)!!.toInt(), list.size())
        assertTrue(list.get(0).has("id") && list.get(0).has("nameEn") && list.get(0).has("nameAr"))
        // the ids it returns are accepted by doctor signup
        val email = "dr-${UUID.randomUUID()}@example.com"
        val code = api.body(invite(email, "DOCTOR")).get("code").asString()
        assertEquals(201, api.post("/api/v1/auth/signup/staff", staffBody(code, email, mapOf("specialtyIds" to listOf(list.get(0).get("id").asInt())))).response.status)
    }

    @Test
    fun `managers get a push when staff sign up, and stop getting it after unregistering`() {
        val token = "fcm-${UUID.randomUUID()}"
        assertEquals(204, api.post("/api/v1/me/devices", mapOf("fcmToken" to token, "platform" to "ANDROID", "locale" to "en"), manager).response.status)
        assertEquals(400, api.post("/api/v1/me/devices", mapOf("fcmToken" to token, "platform" to "WINDOWS"), manager).response.status)
        assertEquals(204, api.post("/api/v1/me/devices", mapOf("fcmToken" to token, "platform" to "ANDROID", "locale" to "en"), manager).response.status) // idempotent
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM device_tokens WHERE fcm_token = ?", Long::class.java, token))

        val email = "dr-${UUID.randomUUID()}@example.com"
        val code = api.body(invite(email, "DOCTOR")).get("code").asString()
        val userId = api.body(api.post("/api/v1/auth/signup/staff", staffBody(code, email, mapOf("specialtyIds" to specialtyIds())))).get("userId").asString()
        val pushed = push.sent.filter { it.deviceToken == token }
        assertEquals(1, pushed.size)
        assertEquals(userId, pushed[0].data["userId"])
        assertEquals("New join request", pushed[0].title)

        // another user cannot unregister this device; the owner can
        val other = api.login(api.user(branch, Role.MANAGER).email)
        assertEquals(204, api.call("DELETE", "/api/v1/me/devices", mapOf("fcmToken" to token), other).response.status)
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM device_tokens WHERE fcm_token = ? AND revoked_at IS NULL", Long::class.java, token))
        assertEquals(204, api.call("DELETE", "/api/v1/me/devices", mapOf("fcmToken" to token), manager).response.status)
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM device_tokens WHERE fcm_token = ? AND revoked_at IS NULL", Long::class.java, token))
        val email2 = "dr-${UUID.randomUUID()}@example.com"
        val code2 = api.body(invite(email2, "DOCTOR")).get("code").asString()
        api.post("/api/v1/auth/signup/staff", staffBody(code2, email2, mapOf("specialtyIds" to specialtyIds())))
        assertEquals(1, push.sent.count { it.deviceToken == token })
    }

    @Test
    fun `a role in a staff signup body is ignored, the role comes from the invitation`() {
        val email = "as-${UUID.randomUUID()}@example.com"
        val code = api.body(invite(email, "ASSISTANT")).get("code").asString()
        val signup = api.post("/api/v1/auth/signup/staff", staffBody(code, email, mapOf("role" to "MANAGER")))
        assertEquals(201, signup.response.status)
        assertEquals("ASSISTANT", jdbc.queryForObject("SELECT role FROM users WHERE id = ?::uuid", String::class.java, api.body(signup).get("userId").asString()))
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM users WHERE lower(email) = ? AND role = 'MANAGER'", Long::class.java, email))
    }

    @Test
    fun `an assistant is still approved when the invited doctor got another assistant or was removed`() {
        // doctor A: gets another assistant after the invitation
        val (doctorA, _) = onboardDoctor()
        val emailA = "as-${UUID.randomUUID()}@example.com"
        val assistantA = api.body(api.post("/api/v1/auth/signup/staff", staffBody(api.body(invite(emailA, "ASSISTANT", doctorA)).get("code").asString(), emailA))).get("userId").asString()
        val rival = api.user(branch, Role.ASSISTANT)
        assertEquals(200, api.put("/api/v1/doctors/$doctorA/assistant", mapOf("assistantId" to rival.id.toString()), manager).response.status)
        val approvedA = api.post("/api/v1/approvals/$assistantA/approve", token = manager)
        assertEquals(200, approvedA.response.status)
        assertEquals("doctor-has-assistant", api.body(approvedA).get("assistantLink").asString())
        assertEquals("APPROVED", jdbc.queryForObject("SELECT status FROM users WHERE id = ?::uuid", String::class.java, assistantA))
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM doctor_assistants WHERE assistant_id = ?::uuid", Long::class.java, assistantA))

        // doctor B: removed after the invitation
        val (doctorB, _) = onboardDoctor()
        val emailB = "as-${UUID.randomUUID()}@example.com"
        val assistantB = api.body(api.post("/api/v1/auth/signup/staff", staffBody(api.body(invite(emailB, "ASSISTANT", doctorB)).get("code").asString(), emailB))).get("userId").asString()
        assertEquals(204, api.delete("/api/v1/users/$doctorB", manager).response.status)
        val approvedB = api.post("/api/v1/approvals/$assistantB/approve", token = manager)
        assertEquals(200, approvedB.response.status)
        assertEquals("doctor-unavailable", api.body(approvedB).get("assistantLink").asString())
        assertEquals(204, mail.extract(emailB, "otp=([A-Z0-9]{8})").let { api.post("/api/v1/auth/verify-otp", mapOf("email" to emailB, "otp" to it)).response.status })
        // the audit row records what happened to the link
        assertEquals("doctor-unavailable", jdbc.queryForObject("SELECT details->>'assistantLink' FROM audit_log WHERE action = 'USER_APPROVED' AND entity_id = ?", String::class.java, assistantB))
    }

    @Test
    fun `an assistant is still approved when the invited doctor is suspended, and the audit row records the outcome and statuses`() {
        val (doctor, _) = onboardDoctor()
        val email = "as-${UUID.randomUUID()}@example.com"
        val assistant = api.body(api.post("/api/v1/auth/signup/staff", staffBody(api.body(invite(email, "ASSISTANT", doctor)).get("code").asString(), email))).get("userId").asString()
        assertEquals(200, api.post("/api/v1/users/$doctor/suspend", token = manager).response.status)
        val approved = api.post("/api/v1/approvals/$assistant/approve", token = manager)
        assertEquals(200, approved.response.status)
        assertEquals("invalid-link-target", api.body(approved).get("assistantLink").asString())
        val details = jdbc.queryForObject("SELECT details::text FROM audit_log WHERE action = 'USER_APPROVED' AND entity_id = ?", String::class.java, assistant)!!
        assertTrue(details.contains("\"fromStatus\": \"PENDING\"") && details.contains("\"toStatus\": \"APPROVED\"") && details.contains("\"role\": \"ASSISTANT\"") && details.contains("invalid-link-target"), details)
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM doctor_assistants WHERE assistant_id = ?::uuid", Long::class.java, assistant))
    }
}
