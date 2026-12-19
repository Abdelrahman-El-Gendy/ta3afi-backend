package com.ta3afi.assistants

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityListeners
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.annotation.CreatedDate
import org.springframework.data.annotation.LastModifiedDate
import org.springframework.data.jpa.domain.support.AuditingEntityListener
import org.springframework.data.jpa.repository.JpaRepository
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "doctor_assistants")
@EntityListeners(AuditingEntityListener::class)
class DoctorAssistant(
    @Column(name = "doctor_id", nullable = false) var doctorId: UUID,
    @Column(name = "assistant_id", nullable = false) var assistantId: UUID,
    @Column(name = "assigned_by", nullable = false) var assignedBy: UUID,
    @Column(name = "chosen_by_doctor", nullable = false) var chosenByDoctor: Boolean = false,
    @Column(name = "assigned_at", nullable = false) var assignedAt: Instant = Instant.now(),
    @Column(name = "unassigned_at") var unassignedAt: Instant? = null,
) {
    @Id @GeneratedValue(strategy = GenerationType.UUID) var id: UUID? = null
    @CreatedDate @Column(name = "created_at", nullable = false, updatable = false) var createdAt: Instant? = null
    @LastModifiedDate @Column(name = "updated_at", nullable = false) var updatedAt: Instant? = null
}

interface DoctorAssistantRepository : JpaRepository<DoctorAssistant, UUID> {
    fun existsByDoctorIdAndUnassignedAtIsNull(doctorId: UUID): Boolean
    fun existsByAssistantIdAndUnassignedAtIsNull(assistantId: UUID): Boolean
    fun findByAssistantIdAndUnassignedAtIsNull(assistantId: UUID): DoctorAssistant?
    fun findByDoctorIdAndUnassignedAtIsNull(doctorId: UUID): DoctorAssistant?

    /**
     * Inserts the link unless a unique index already forbids it; returns 0 then. Unlike a failed `save`, this
     * does not abort the PostgreSQL transaction, so a lost race never turns the caller's commit into a 500.
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = false)
    @org.springframework.data.jpa.repository.Query(
        nativeQuery = true,
        value = "INSERT INTO doctor_assistants (doctor_id, assistant_id, assigned_by, chosen_by_doctor) " +
            "VALUES (:doctorId, :assistantId, :assignedBy, :chosen) ON CONFLICT DO NOTHING",
    )
    fun insertIfFree(doctorId: UUID, assistantId: UUID, assignedBy: UUID, chosen: Boolean): Int
}
