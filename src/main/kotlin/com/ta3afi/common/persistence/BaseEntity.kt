package com.ta3afi.common.persistence

import jakarta.persistence.Column
import jakarta.persistence.EntityListeners
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.MappedSuperclass
import org.springframework.data.annotation.CreatedBy
import org.springframework.data.annotation.CreatedDate
import org.springframework.data.annotation.LastModifiedDate
import org.springframework.data.jpa.domain.support.AuditingEntityListener
import java.time.Instant
import java.util.UUID

/**
 * Audit fields shared by every mutable entity: created_at, updated_at, created_by.
 * The database trigger also maintains updated_at (it powers incremental sync).
 */
@MappedSuperclass
@EntityListeners(AuditingEntityListener::class)
abstract class BaseEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    var id: UUID? = null

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Instant? = null

    @LastModifiedDate
    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant? = null

    @CreatedBy
    @Column(name = "created_by", updatable = false)
    var createdBy: UUID? = null

    override fun equals(other: Any?): Boolean =
        this === other || (other is BaseEntity && javaClass == other.javaClass && id != null && id == other.id)

    override fun hashCode(): Int = javaClass.hashCode()
}
