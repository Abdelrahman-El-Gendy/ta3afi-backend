package com.ta3afi.assistants

import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.ConflictException
import com.ta3afi.common.error.NotFoundException
import com.ta3afi.users.CurrentUserService
import com.ta3afi.users.Role
import com.ta3afi.users.User
import com.ta3afi.users.UserRepository
import com.ta3afi.users.UserStatus
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** Design rule 2: one assistant per doctor for now, checked here so it can be relaxed later. The DB already allows one doctor per assistant. */
@Service
class AssistantLinkService(
    private val links: DoctorAssistantRepository,
    private val users: UserRepository,
    private val current: CurrentUserService,
) {
    /** Doctor chooses their own assistant. */
    @Transactional
    @Audited(action = "ASSISTANT_LINKED", entityType = "DOCTOR_ASSISTANT", entityId = "#result.id")
    fun chooseAssistant(assistantId: UUID): DoctorAssistant {
        val doctor = current.user()
        return link(doctor, current.inMyBranch(assistantId), assignedBy = doctor.id!!, chosenByDoctor = true)
    }

    /** Manager links any doctor and assistant of their branch. */
    @Transactional
    @Audited(action = "ASSISTANT_LINKED", entityType = "DOCTOR_ASSISTANT", entityId = "#result.id")
    fun managerLink(doctorId: UUID, assistantId: UUID): DoctorAssistant {
        val manager = current.user()
        return link(current.inMyBranch(doctorId), current.inMyBranch(assistantId), assignedBy = manager.id!!, chosenByDoctor = false)
    }

    @Transactional
    @Audited(action = "ASSISTANT_UNLINKED", entityType = "USER", entityId = "#p0")
    fun unlink(assistantId: UUID) {
        current.inMyBranch(assistantId)
        val link = links.findByAssistantIdAndUnassignedAtIsNull(assistantId) ?: throw NotFoundException("assistant link")
        link.unassignedAt = Instant.now()
    }

    /** Used by approval and invitation checks. */
    fun link(doctor: User, assistant: User, assignedBy: UUID, chosenByDoctor: Boolean): DoctorAssistant {
        if (doctor.role != Role.DOCTOR || doctor.status != UserStatus.VERIFIED) throw ConflictException("invalid-link-target")
        if (assistant.role != Role.ASSISTANT || assistant.status !in listOf(UserStatus.APPROVED, UserStatus.VERIFIED)) throw ConflictException("invalid-link-target")
        if (doctor.branchId != assistant.branchId) throw ConflictException("invalid-link-target")
        users.lockById(doctor.id!!) // two concurrent links for one doctor wait here, so the check below cannot be raced
        if (links.existsByDoctorIdAndUnassignedAtIsNull(doctor.id!!)) throw ConflictException("doctor-has-assistant")
        if (links.existsByAssistantIdAndUnassignedAtIsNull(assistant.id!!)) throw ConflictException("assistant-already-linked")
        try {
            return links.saveAndFlush(DoctorAssistant(doctor.id!!, assistant.id!!, assignedBy, chosenByDoctor))
        } catch (e: DataIntegrityViolationException) {
            throw ConflictException("assistant-already-linked")
        }
    }

    fun doctorIsFree(doctorId: UUID) = !links.existsByDoctorIdAndUnassignedAtIsNull(doctorId)
}
