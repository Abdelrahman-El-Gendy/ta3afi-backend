package com.ta3afi.common.audit

/**
 * Before/after facts for the audit row of the @Audited method that is currently running, e.g.
 * `AuditDetails.put("fromRole", "DOCTOR")`. [AuditAspect] reads them when the method returns and clears them.
 * Only ids, roles, statuses and codes belong here: never passwords, tokens, OTPs or free text.
 */
object AuditDetails {
    private val current = ThreadLocal<MutableMap<String, Any?>>()

    fun put(key: String, value: Any?) {
        val map = current.get() ?: return // not inside an @Audited call: nothing to record
        map[key] = value?.let { if (it is Enum<*>) it.name else it }
    }

    /** Starts a fresh scope and returns the enclosing one (audited calls can nest). */
    internal fun open(): MutableMap<String, Any?>? {
        val outer = current.get()
        current.set(linkedMapOf())
        return outer
    }

    internal fun snapshot(): Map<String, Any?> = current.get()?.toMap() ?: emptyMap()

    internal fun close(outer: MutableMap<String, Any?>?) {
        if (outer == null) current.remove() else current.set(outer)
    }
}
