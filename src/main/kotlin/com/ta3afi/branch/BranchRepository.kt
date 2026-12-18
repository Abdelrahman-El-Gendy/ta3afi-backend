package com.ta3afi.branch

import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID

interface BranchRepository : JpaRepository<Branch, UUID> {
    fun findFirstByDeletedAtIsNullOrderByCreatedAtAsc(): Branch?
}
