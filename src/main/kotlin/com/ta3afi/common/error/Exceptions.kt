package com.ta3afi.common.error

import org.springframework.http.HttpStatus

/**
 * Base for expected business errors. [code] selects the localized texts
 * `problem.<code>.title` / `problem.<code>.detail` in messages*.properties.
 */
open class ApiException(
    val status: HttpStatus,
    val code: String,
    val args: Array<out Any> = emptyArray(),
) : RuntimeException(code)

class NotFoundException(resource: String) : ApiException(HttpStatus.NOT_FOUND, "not-found", arrayOf(resource))

class ConflictException(code: String = "conflict", vararg args: Any) : ApiException(HttpStatus.CONFLICT, code, args)

class BadRequestException(code: String = "bad-request", vararg args: Any) : ApiException(HttpStatus.BAD_REQUEST, code, args)

class TooManyRequestsException(val retryAfterSeconds: Long) :
    ApiException(HttpStatus.TOO_MANY_REQUESTS, "too-many-requests", arrayOf(retryAfterSeconds))
