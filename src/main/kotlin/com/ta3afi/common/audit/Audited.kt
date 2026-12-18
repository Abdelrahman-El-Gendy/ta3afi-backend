package com.ta3afi.common.audit

/**
 * Marks a service method whose successful execution must be written to `audit_log`.
 *
 * @param action e.g. USER_APPROVED, SETTINGS_CHANGED, PERMISSION_GRANTED
 * @param entityType e.g. USER, BRANCH_SETTINGS
 * @param entityId optional SpEL, evaluated with `#result` and the method parameters (`#p0`, `#name`).
 *                 Example: `"#result.id"`. Never put secrets in it.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class Audited(val action: String, val entityType: String, val entityId: String = "")
