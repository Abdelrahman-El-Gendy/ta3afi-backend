package com.ta3afi.auth

import com.ta3afi.users.Seniority
import com.ta3afi.users.UserStatus
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Past
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/** One password rule for signup and manager creation (the seed uses the same minimum). */
const val PASSWORD_MIN = 12
private const val PASSWORD_MSG = "password must be 12 to 64 characters"

/** There is deliberately no role field: signup can never select MANAGER (or any role). */
data class PatientSignupRequest(
    @field:NotBlank @field:Email @field:Size(max = 254) val email: String,
    @field:NotBlank @field:Size(min = PASSWORD_MIN, max = 64, message = PASSWORD_MSG) val password: String,
    @field:NotBlank @field:Size(max = 100) val firstName: String,
    @field:NotBlank @field:Size(max = 100) val lastName: String,
    @field:Size(max = 30) val phone: String? = null,
    @field:Past val dateOfBirth: LocalDate? = null,
    @field:Pattern(regexp = "MALE|FEMALE") val gender: String? = null,
    @field:Size(max = 100) val emergencyContactName: String? = null,
    @field:Size(max = 30) val emergencyContactPhone: String? = null,
    /** Optional while there is one branch. */
    val branchId: UUID? = null,
)

/** The role and branch come from the invitation, never from the request. */
data class StaffSignupRequest(
    @field:NotBlank val invitationCode: String,
    @field:NotBlank @field:Email @field:Size(max = 254) val email: String,
    @field:NotBlank @field:Size(min = PASSWORD_MIN, max = 64, message = PASSWORD_MSG) val password: String,
    @field:NotBlank @field:Size(max = 100) val firstName: String,
    @field:NotBlank @field:Size(max = 100) val lastName: String,
    @field:Size(max = 30) val phone: String? = null,
    @field:NotNull val seniority: Seniority,
    @field:NotNull val shiftStart: LocalTime,
    @field:NotNull val shiftEnd: LocalTime,
    @field:NotNull val joinDate: LocalDate,
    val expectedPromotionDate: LocalDate? = null,
    /** Required for doctors (at least one), ignored for assistants. */
    val specialtyIds: List<Short> = emptyList(),
    val primarySpecialtyId: Short? = null,
)

data class SignupResponse(val userId: UUID, val status: UserStatus)

data class VerifyOtpRequest(
    @field:NotBlank @field:Email val email: String,
    @field:NotBlank @field:Size(max = 32) val otp: String,
)

data class EmailRequest(@field:NotBlank @field:Email val email: String)

data class LoginRequest(
    @field:NotBlank @field:Email val email: String,
    @field:NotBlank @field:Size(max = 128) val password: String,
    @field:Size(max = 100) val deviceName: String? = null,
)

data class RefreshRequest(
    @field:NotBlank @field:Size(max = 200) val refreshToken: String,
    @field:Size(max = 100) val deviceName: String? = null,
)

data class TokenResponse(
    val accessToken: String,
    val tokenType: String = "Bearer",
    val expiresIn: Long,
    val refreshToken: String,
    val refreshExpiresIn: Long,
)
