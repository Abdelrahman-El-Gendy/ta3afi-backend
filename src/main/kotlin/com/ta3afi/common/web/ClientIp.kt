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
        return normalize(raw.substringBefore('%')) // drop an IPv6 zone id
    }

    /** A canonical IPv4/IPv6 literal, or null for anything else (never does a DNS lookup). */
    internal fun normalize(value: String): String? {
        if (':' in value) {
            if (!IPV6_CHARS.matches(value)) return null
            // contains ':' so it can only be parsed as a literal, never resolved through DNS
            return runCatching { java.net.InetAddress.getByName(value).hostAddress }.getOrNull()?.substringBefore('%')
        }
        val m = IPV4.matchEntire(value) ?: return null
        return value.takeIf { m.groupValues.drop(1).all { it.toInt() <= 255 } }
    }

    private val IPV6_CHARS = Regex("[0-9a-fA-F:.]+")
    private val IPV4 = Regex("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})")
}
