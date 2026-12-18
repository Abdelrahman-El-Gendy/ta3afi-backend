package com.ta3afi.users

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import jakarta.persistence.LockModeType
import java.util.UUID

interface UserRepository : JpaRepository<User, UUID>, JpaSpecificationExecutor<User> {
    fun findByEmailIgnoreCaseAndDeletedAtIsNull(email: String): User?
    fun existsByEmailIgnoreCaseAndDeletedAtIsNull(email: String): Boolean
    fun findByIdAndDeletedAtIsNull(id: UUID): User?

    /** SELECT ... FOR UPDATE: serialises changes that must see a consistent view of this user (e.g. one assistant per doctor). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    fun lockById(id: UUID): User?
    fun findByBranchIdAndRoleAndStatusAndDeletedAtIsNull(branchId: UUID, role: Role, status: UserStatus): List<User>
    fun countByBranchIdAndRoleAndStatusAndDeletedAtIsNull(branchId: UUID, role: Role, status: UserStatus): Long
}

interface StaffProfileRepository : JpaRepository<StaffProfile, UUID>

interface PatientProfileRepository : JpaRepository<PatientProfile, UUID>
