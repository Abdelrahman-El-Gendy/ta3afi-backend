package com.ta3afi.branch

import com.ta3afi.common.persistence.BaseEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant

/** One row now, many later. The display name is data, never hardcoded. */
@Entity
@Table(name = "branches")
class Branch(
    @Column(nullable = false)
    var name: String,
    var address: String? = null,
    var phone: String? = null,
    @Column(nullable = false)
    var timezone: String = "Africa/Cairo",
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, columnDefinition = "char(3)", length = 3)
    var currency: String = "EGP",
    @Column(name = "deleted_at")
    var deletedAt: Instant? = null,
) : BaseEntity()
