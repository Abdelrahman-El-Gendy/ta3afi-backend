package com.ta3afi.common.security

import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.ProblemFactory
import com.nimbusds.jose.jwk.source.ImmutableSecret
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.convert.converter.Converter
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.config.Customizer
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtEncoder
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.AccessDeniedHandler
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.cors.UrlBasedCorsConfigurationSource
import javax.crypto.spec.SecretKeySpec

@Configuration
@EnableMethodSecurity
class SecurityConfig(private val props: AppProperties) {

    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        entryPoint: AuthenticationEntryPoint,
        deniedHandler: AccessDeniedHandler,
    ): SecurityFilterChain {
        http
            // CSRF is disabled ONLY because the API is stateless and authenticated by a bearer token
            // in the Authorization header (no cookies, no session). See docs/decisions.md ADR-006.
            .csrf { it.disable() }
            .cors(Customizer.withDefaults())
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests {
                it.requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                    .requestMatchers("/api/v1/auth/**").permitAll()
                    // Authenticated by the gateway's HMAC signature instead of a token.
                    .requestMatchers(HttpMethod.POST, "/api/v1/payments/webhooks/paymob").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/v1/specialties").permitAll()
                    .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                    .requestMatchers("/actuator/**").denyAll()
                    .anyRequest().authenticated()
            }
            .oauth2ResourceServer { rs ->
                rs.jwt { it.jwtAuthenticationConverter(jwtAuthenticationConverter()) }
                rs.authenticationEntryPoint(entryPoint)
                rs.accessDeniedHandler(deniedHandler)
            }
            .exceptionHandling {
                it.authenticationEntryPoint(entryPoint)
                it.accessDeniedHandler(deniedHandler)
            }
        return http.build()
    }

    /** The `role` claim becomes ROLE_<role>. Permissions are never read from the token: they are checked against the database. */
    @Bean
    fun jwtAuthenticationConverter(): Converter<org.springframework.security.oauth2.jwt.Jwt, out AbstractAuthenticationToken> {
        val converter = JwtAuthenticationConverter()
        converter.setJwtGrantedAuthoritiesConverter { jwt ->
            val authorities = mutableListOf<GrantedAuthority>()
            jwt.getClaimAsString(JwtClaims.ROLE)?.let { authorities += SimpleGrantedAuthority("ROLE_$it") }
            authorities
        }
        return converter
    }

    private fun secretKey() = SecretKeySpec(props.jwt.secret.toByteArray(Charsets.UTF_8), "HmacSHA256")

    @Bean
    fun jwtDecoder(): JwtDecoder {
        require(props.jwt.secret.toByteArray(Charsets.UTF_8).size >= 32) { "JWT_SECRET must be at least 32 bytes" }
        val decoder = NimbusJwtDecoder.withSecretKey(secretKey()).macAlgorithm(MacAlgorithm.HS256).build()
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(props.jwt.issuer))
        return decoder
    }

    /** Used by the auth phase to issue access tokens. */
    @Bean
    fun jwtEncoder(): JwtEncoder = NimbusJwtEncoder(ImmutableSecret(secretKey()))

    @Bean
    fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()

    @Bean
    fun corsConfigurationSource(): CorsConfigurationSource {
        val cfg = CorsConfiguration().apply {
            allowedOrigins = props.cors.allowedOrigins
            allowedMethods = props.cors.allowedMethods
            allowedHeaders = props.cors.allowedHeaders
            maxAge = props.cors.maxAgeSeconds
            allowCredentials = false
        }
        return UrlBasedCorsConfigurationSource().apply { registerCorsConfiguration("/api/**", cfg) }
    }

    @Bean
    fun authenticationEntryPoint(problems: ProblemFactory): AuthenticationEntryPoint =
        AuthenticationEntryPoint { req: HttpServletRequest, res: HttpServletResponse, _ ->
            problems.write(req, res, HttpStatus.UNAUTHORIZED, "unauthorized")
        }

    @Bean
    fun accessDeniedHandler(problems: ProblemFactory): AccessDeniedHandler =
        AccessDeniedHandler { req, res, _ -> problems.write(req, res, HttpStatus.FORBIDDEN, "forbidden") }
}
