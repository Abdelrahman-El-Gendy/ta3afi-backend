package com.ta3afi.auth

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirements
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** Public endpoints (permitted in SecurityConfig); each one is rate limited per IP and per account. */
@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Auth")
@SecurityRequirements
@PreAuthorize("permitAll()")
class AuthController(private val auth: AuthService) {

    @PostMapping("/signup/patient")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Patient signup. An OTP is emailed; verify it before logging in. No manager approval needed.")
    fun signupPatient(@Valid @RequestBody body: PatientSignupRequest) = auth.signupPatient(body)

    @PostMapping("/signup/staff")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Doctor or assistant signup with an invitation code. The account stays PENDING until a manager approves it.")
    fun signupStaff(@Valid @RequestBody body: StaffSignupRequest) = auth.signupStaff(body)

    @PostMapping("/verify-otp")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Confirm the email with the OTP. Patients: right after signup. Staff: after approval.")
    fun verifyOtp(@Valid @RequestBody body: VerifyOtpRequest) = auth.verifyOtp(body.email, body.otp)

    @PostMapping("/resend-otp")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Send a new OTP. Always answers 202.")
    fun resendOtp(@Valid @RequestBody body: EmailRequest) = auth.resendOtp(body.email)

    @PostMapping("/login")
    @Operation(summary = "Login with email and password (VERIFIED accounts only). Returns an access token and a rotating refresh token.")
    fun login(@Valid @RequestBody body: LoginRequest) = auth.login(body)

    @PostMapping("/refresh")
    @Operation(summary = "Exchange a refresh token for a new pair. The old refresh token stops working; reusing it revokes the session.")
    fun refresh(@Valid @RequestBody body: RefreshRequest) = auth.refresh(body.refreshToken, body.deviceName)

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Revoke the refresh token's whole session")
    fun logout(@Valid @RequestBody body: RefreshRequest) = auth.logout(body.refreshToken)
}
