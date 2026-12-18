package com.ta3afi.branch

import com.ta3afi.common.error.NotFoundException
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
@Transactional(readOnly = true)
class BranchService(private val branches: BranchRepository) {
    fun get(id: UUID): Branch =
        branches.findById(id).filter { it.deletedAt == null }.orElseThrow { NotFoundException("branch") }

    fun list(pageable: Pageable): Page<Branch> = branches.findByDeletedAtIsNull(pageable)
}
