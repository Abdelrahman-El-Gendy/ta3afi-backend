package com.ta3afi.common.web

import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/**
 * The peer address of the current request. X-Forwarded-For is deliberately NOT trusted here:
 * behind a proxy, configure `server.forward-headers-strategy` so the container resolves it safely.
 */
object ClientIp {
    fun current(): String = currentOrNull() ?: "unknown"

    /** A value that is safe to cast to a PostgreSQL `inet`, or null (no request, or not an IP literal). */
    fun currentOrNull(): String? {
        val raw = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.remoteAddr ?: return null
        val ip = raw.substringBefore('%') // drop an IPv6 zone id
        return ip.takeIf { IP_LITERAL.matches(it) }
    }

    private val IP_LITERAL = Regex("[0-9a-fA-F:.]+")
}
