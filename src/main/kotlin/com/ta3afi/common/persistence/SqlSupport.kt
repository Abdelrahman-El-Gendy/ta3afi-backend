package com.ta3afi.common.persistence

import com.ta3afi.common.web.PageResponse
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** PostgreSQL drivers do not bind [Instant]; timestamptz parameters go in as UTC offset date-times. */
fun Instant.db(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()
fun ResultSet.uuid(column: String): UUID? = getObject(column, UUID::class.java)
fun ResultSet.date(column: String): LocalDate? = getObject(column, LocalDate::class.java)
fun ResultSet.time(column: String): LocalTime? = getObject(column, LocalTime::class.java)
fun ResultSet.shortOrNull(column: String): Short? = getShort(column).takeUnless { wasNull() }

/**
 * Pagination for JDBC lists (core rule: pagination on every list). The order is fixed by the caller
 * (never taken from the client, so no sort-injection) and `page`/`size` come from the capped [Pageable].
 */
fun <T> JdbcClient.page(
    select: String,
    from: String,
    params: Map<String, Any?>,
    orderBy: String,
    pageable: Pageable,
    mapper: RowMapper<T>,
): PageResponse<T> {
    val total = sql("SELECT count(*) FROM $from").params(params).query(Long::class.javaObjectType).single()
    val items = sql("SELECT $select FROM $from ORDER BY $orderBy LIMIT :_limit OFFSET :_offset")
        .params(params).param("_limit", pageable.pageSize).param("_offset", pageable.offset)
        .query(mapper).list()
    val size = pageable.pageSize
    return PageResponse(items, pageable.pageNumber, size, total, ((total + size - 1) / size).toInt())
}
