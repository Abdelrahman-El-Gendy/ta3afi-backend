package com.ta3afi.common.error

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.MessageSource
import org.springframework.context.i18n.LocaleContextHolder
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.stereotype.Component
import org.springframework.web.servlet.LocaleResolver
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.time.Instant

/** Single place that builds RFC 7807 Problem Details with localized (ar/en) title and detail. */
@Component
class ProblemFactory(
    private val messages: MessageSource,
    private val localeResolver: LocaleResolver,
    private val json: JsonMapper,
) {
    fun create(status: HttpStatus, code: String, vararg args: Any): ProblemDetail {
        val locale = LocaleContextHolder.getLocale()
        val title = messages.getMessage("problem.$code.title", args, status.reasonPhrase, locale)!!
        val detail = messages.getMessage("problem.$code.detail", args, title, locale)!!
        return ProblemDetail.forStatusAndDetail(status, detail).apply {
            this.title = title
            type = URI.create("urn:ta3afi:problem:$code")
            setProperty("code", code)
            setProperty("timestamp", Instant.now().toString())
        }
    }

    /** For failures raised inside the security filter chain, before Spring MVC is reached. */
    fun write(req: HttpServletRequest, res: HttpServletResponse, status: HttpStatus, code: String) {
        LocaleContextHolder.setLocale(localeResolver.resolveLocale(req))
        try {
            val problem = create(status, code).apply { instance = URI.create(req.requestURI) }
            res.status = status.value()
            res.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
            res.characterEncoding = "UTF-8"
            res.writer.write(json.writeValueAsString(problem))
        } finally {
            LocaleContextHolder.resetLocaleContext()
        }
    }
}
