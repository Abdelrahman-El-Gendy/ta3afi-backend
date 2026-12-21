package com.ta3afi.common.error

import jakarta.validation.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.AuthenticationException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.WebRequest
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

/**
 * The only @ControllerAdvice in the app. Every error leaves as application/problem+json.
 * Extends ResponseEntityExceptionHandler so standard MVC errors (404, 405, 415, bad JSON...) are covered too.
 */
@RestControllerAdvice
class GlobalExceptionHandler(private val problems: ProblemFactory) : ResponseEntityExceptionHandler() {

    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ApiException::class)
    fun handleApi(ex: ApiException): ResponseEntity<ProblemDetail> {
        val problem = problems.create(ex.status, ex.code, *ex.args)
        val builder = ResponseEntity.status(ex.status)
        if (ex is TooManyRequestsException) builder.header(HttpHeaders.RETRY_AFTER, ex.retryAfterSeconds.toString())
        return builder.body(problem)
    }

    /** A deadlock victim or a lock timeout: nothing was changed, the client may simply retry. */
    @ExceptionHandler(org.springframework.dao.PessimisticLockingFailureException::class)
    fun handleLockFailure(ex: org.springframework.dao.PessimisticLockingFailureException): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(problems.create(HttpStatus.CONFLICT, "concurrent-update"))

    /**
     * Spring translates PostgreSQL deadlocks (40P01) but NOT lock timeouts (55P03): those arrive uncategorised.
     * Both mean "nothing was saved, retry"; any other uncategorised SQL error stays a 500.
     */
    @ExceptionHandler(org.springframework.jdbc.UncategorizedSQLException::class)
    fun handleUncategorizedSql(ex: org.springframework.jdbc.UncategorizedSQLException): ResponseEntity<ProblemDetail> =
        if (ex.sqlException?.sqlState in RETRYABLE_SQL_STATES) {
            ResponseEntity.status(HttpStatus.CONFLICT).body(problems.create(HttpStatus.CONFLICT, "concurrent-update"))
        } else {
            handleUnexpected(ex)
        }

    @ExceptionHandler(AccessDeniedException::class)
    fun handleDenied(ex: AccessDeniedException): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(HttpStatus.FORBIDDEN).body(problems.create(HttpStatus.FORBIDDEN, "forbidden"))

    @ExceptionHandler(AuthenticationException::class)
    fun handleUnauthenticated(ex: AuthenticationException): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(problems.create(HttpStatus.UNAUTHORIZED, "unauthorized"))

    @ExceptionHandler(ConstraintViolationException::class)
    fun handleConstraint(ex: ConstraintViolationException): ResponseEntity<ProblemDetail> {
        val problem = problems.create(HttpStatus.BAD_REQUEST, "validation")
        problem.setProperty("errors", ex.constraintViolations.map {
            mapOf("field" to it.propertyPath.toString(), "message" to it.message)
        })
        return ResponseEntity.badRequest().body(problem)
    }

    override fun handleMethodArgumentNotValid(
        ex: MethodArgumentNotValidException,
        headers: HttpHeaders,
        status: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        val problem = problems.create(HttpStatus.BAD_REQUEST, "validation")
        problem.setProperty("errors", ex.bindingResult.fieldErrors.map {
            mapOf("field" to it.field, "message" to (it.defaultMessage ?: "invalid"))
        })
        return ResponseEntity.badRequest().body(problem)
    }

    /** Every built-in MVC error (404, 405, 406, 415, unreadable body...) leaves through [ProblemFactory] too. */
    override fun handleExceptionInternal(
        ex: Exception,
        body: Any?,
        headers: HttpHeaders,
        statusCode: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        val status = HttpStatus.valueOf(statusCode.value())
        val problem = when (status) {
            HttpStatus.NOT_FOUND -> problems.create(status, "not-found", "endpoint")
            HttpStatus.METHOD_NOT_ALLOWED -> problems.create(status, "method-not-allowed")
            HttpStatus.NOT_ACCEPTABLE -> problems.create(status, "not-acceptable")
            HttpStatus.UNSUPPORTED_MEDIA_TYPE -> problems.create(status, "unsupported-media-type")
            else -> if (status.is5xxServerError) problems.create(status, "internal") else problems.create(status, "bad-request")
        }
        return ResponseEntity(problem, headers, status)
    }

    @ExceptionHandler(Exception::class)
    fun handleUnexpected(ex: Exception): ResponseEntity<ProblemDetail> {
        log.error("Unhandled exception", ex)
        // Never leak internals to the client.
        return ResponseEntity.internalServerError().body(problems.create(HttpStatus.INTERNAL_SERVER_ERROR, "internal"))
    }

    private companion object {
        val RETRYABLE_SQL_STATES = setOf("40P01", "55P03")
    }
}
