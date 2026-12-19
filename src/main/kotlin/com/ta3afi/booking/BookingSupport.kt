package com.ta3afi.booking

import com.ta3afi.common.error.ApiException
import com.ta3afi.common.persistence.db
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Statuses that no longer hold a slot (the same list as the partial unique index `uq_appointments_live_slot`). */
const val NOT_LIVE = "'CANCELLED','NO_SHOW','REASSIGN_NEEDED'"

/** Statuses a patient or manager may still cancel, and a manager may still move to another slot. */
val CHANGEABLE = listOf("BOOKED", "CONFIRMED", "UNCONFIRMED", "REASSIGN_NEEDED")

/** Statuses that still hold a slot but have not started: the only ones reminders, holidays and leave may touch. */
val NOT_STARTED = listOf("BOOKED", "CONFIRMED", "UNCONFIRMED")

fun forbidden(): Nothing = throw ApiException(HttpStatus.FORBIDDEN, "forbidden")

/** All times are stored in UTC; a branch's own timezone only decides what "a day" and "08:00" mean. */
@Component
class BranchClock(private val jdbc: JdbcClient) {
    fun zone(branchId: UUID): ZoneId =
        jdbc.sql("SELECT timezone FROM branches WHERE id = :id").param("id", branchId)
            .query(String::class.java).optional().map { ZoneId.of(it) }.orElse(ZoneOffset.UTC)

    fun today(branchId: UUID): LocalDate = LocalDate.now(zone(branchId))

    fun dayRange(branchId: UUID, date: LocalDate): Pair<Instant, Instant> {
        val z = zone(branchId)
        return date.atStartOfDay(z).toInstant() to date.plusDays(1).atStartOfDay(z).toInstant()
    }

    fun format(at: Instant, branchId: UUID): String = FORMAT.format(at.atZone(zone(branchId)))

    private companion object {
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    }
}

/** `appointment_events`: the state history of one appointment. */
@Component
class AppointmentEvents(private val jdbc: JdbcClient, private val json: JsonMapper) {
    fun record(appointmentId: UUID, type: String, from: String?, to: String?, actor: UUID?, details: Map<String, Any?> = emptyMap()) {
        jdbc.sql(
            "INSERT INTO appointment_events (appointment_id, event_type, from_status, to_status, actor_id, details) " +
                "VALUES (:a, :t, :f, :to, :actor, CAST(:d AS jsonb))",
        )
            .param("a", appointmentId).param("t", type).param("f", from).param("to", to).param("actor", actor)
            .param("d", json.writeValueAsString(details)).update()
    }
}

fun Instant.param() = db()
