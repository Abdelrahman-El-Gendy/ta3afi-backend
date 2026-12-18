package com.ta3afi.support

import com.ta3afi.branch.Branch
import com.ta3afi.branch.BranchRepository
import com.ta3afi.users.Role
import com.ta3afi.users.User
import com.ta3afi.users.UserRepository
import com.ta3afi.users.UserStatus
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Small helper around MockMvc. Every call comes from its own fake client IP so per-IP rate limits never mix tests up. */
@Component
class TestApi(
    private val mvc: MockMvc,
    private val json: JsonMapper,
    private val users: UserRepository,
    private val branches: BranchRepository,
    private val encoder: PasswordEncoder,
) {
    private val ip = AtomicInteger(1)
    private fun nextIp() = "10.${(ip.get() / 65000) % 250}.${(ip.get() / 250) % 250}.${ip.getAndIncrement() % 250}"

    fun call(method: String, path: String, body: Any? = null, token: String? = null, ipAddress: String? = null, lang: String = "en"): MvcResult {
        val req = MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(method), path)
            .header(HttpHeaders.ACCEPT_LANGUAGE, lang)
            .with { it.remoteAddr = ipAddress ?: nextIp(); it }
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))
        if (token != null) req.header(HttpHeaders.AUTHORIZATION, "Bearer $token")
        return mvc.perform(req).andReturn()
    }

    fun post(path: String, body: Any? = null, token: String? = null, ipAddress: String? = null) = call("POST", path, body, token, ipAddress)
    fun get(path: String, token: String? = null) = call("GET", path, null, token)
    fun put(path: String, body: Any? = null, token: String? = null) = call("PUT", path, body, token)
    fun delete(path: String, token: String? = null) = call("DELETE", path, null, token)

    fun body(r: MvcResult): JsonNode = json.readTree(r.response.contentAsString.ifBlank { "{}" })
    fun code(r: MvcResult): String? = body(r).get("code")?.asString()

    fun newBranch(): Branch = branches.saveAndFlush(Branch(name = "Branch ${UUID.randomUUID()}"))

    fun user(branch: Branch, role: Role, status: UserStatus = UserStatus.VERIFIED, email: String = "${role.name.lowercase()}-${UUID.randomUUID()}@example.com", password: String = PASSWORD): User =
        users.saveAndFlush(User(branch.id!!, role, status, email, encoder.encode(password)!!, "Test", role.name, null, "en"))

    fun login(email: String, password: String = PASSWORD): String {
        val r = post("/api/v1/auth/login", mapOf("email" to email, "password" to password))
        check(r.response.status == 200) { "login failed: ${r.response.contentAsString}" }
        return body(r).get("accessToken").asString()
    }

    companion object {
        const val PASSWORD = "correct-horse-battery"
    }
}
