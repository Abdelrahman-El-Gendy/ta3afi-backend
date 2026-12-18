package com.ta3afi.users

import jakarta.persistence.Column
import jakarta.persistence.EntityListeners
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.annotation.CreatedDate
import org.springframework.data.annotation.LastModifiedDate
import org.springframework.data.jpa.domain.support.AuditingEntityListener
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/** Doctor and assistant data. Only DOCTOR and ASSISTANT users get a row (design rule 1). */
@Entity
@Table(name = "staff_profiles")
@EntityListeners(AuditingEntityListener::class)
class StaffProfile(
    @Id @Column(name = "user_id") var userId: UUID,
    @Enumerated(EnumType.STRING) @Column(nullable = false) var seniority: Seniority,
    @Column(name = "shift_start", nullable = false) var shiftStart: LocalTime,
    @Column(name = "shift_end", nullable = false) var shiftEnd: LocalTime,
    @Column(name = "join_date", nullable = false) var joinDate: LocalDate,
    @Column(name = "expected_promotion_date") var expectedPromotionDate: LocalDate? = null,
) {
    @CreatedDate @Column(name = "created_at", nullable = false, updatable = false) var createdAt: Instant? = null
    @LastModifiedDate @Column(name = "updated_at", nullable = false) var updatedAt: Instant? = null
}

/** Only PATIENT users get a row (design rule 1). */
@Entity
@Table(name = "patient_profiles")
@EntityListeners(AuditingEntityListener::class)
class PatientProfile(
    @Id @Column(name = "user_id") var userId: UUID,
    @Column(name = "date_of_birth") var dateOfBirth: LocalDate? = null,
    var gender: String? = null,
    @Column(name = "emergency_contact_name") var emergencyContactName: String? = null,
    @Column(name = "emergency_contact_phone") var emergencyContactPhone: String? = null,
) {
    @CreatedDate @Column(name = "created_at", nullable = false, updatable = false) var createdAt: Instant? = null
    @LastModifiedDate @Column(name = "updated_at", nullable = false) var updatedAt: Instant? = null
}
