package com.ta3afi.booking

import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

data class EquipmentNeed(@field:NotNull val equipmentId: UUID?, @field:Min(1) @field:Max(100) val quantity: Int = 1)

data class BookRequest(
    @field:NotNull val slotId: UUID?,
    /** Free text from the patient. Sensitive: only the patient and the treating doctor ever read it back. */
    @field:Size(max = 2000) val conditionDescription: String? = null,
    val specialtyId: Short? = null,
    @field:Valid @field:Size(max = 10) val equipment: List<EquipmentNeed> = emptyList(),
    /** True when the slot came from the doctor suggestions (recorded as PATIENT_AI_SUGGESTION). */
    val fromSuggestion: Boolean = false,
)

data class ManagerBookRequest(
    @field:NotNull val patientId: UUID?,
    @field:NotNull val slotId: UUID?,
    @field:Size(max = 2000) val conditionDescription: String? = null,
    val specialtyId: Short? = null,
    @field:Valid @field:Size(max = 10) val equipment: List<EquipmentNeed> = emptyList(),
)

data class AssignRequest(@field:NotNull val slotId: UUID?)

data class CancelRequest(@field:Size(max = 500) val reason: String? = null)

data class PersonRef(val id: UUID, val firstName: String, val lastName: String)

data class EquipmentUse(val equipmentId: UUID, val name: String, val quantity: Int)

/**
 * One appointment as a given role may see it. Fields a role must not read are null and left out of the JSON:
 * - patient: own booking, including the condition text they wrote and the price
 * - doctor: patient name; the condition text only on the single-appointment read, which is logged
 * - manager: who, when, payment; never the condition text
 * - assistant: schedule (who, when, which device) and the amount still due; no condition, no other money
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class AppointmentResponse(
    val id: UUID,
    val status: String,
    val bookedVia: String,
    val doctor: PersonRef,
    val patient: PersonRef?,
    val patientId: UUID?,
    val startsAt: Instant?,
    val endsAt: Instant?,
    val equipment: List<EquipmentUse>,
    val specialtyId: Short?,
    val conditionDescription: String?,
    val price: BigDecimal?,
    val paymentStatus: String?,
    val amountPaid: BigDecimal?,
    val amountDue: BigDecimal?,
    val confirmedAt: Instant?,
    val arrivedAt: Instant?,
    val cancelledAt: Instant?,
    val createdAt: Instant?,
    val updatedAt: Instant?,
    val version: Long,
)

data class SuggestionRequest(
    @field:Size(max = 2000) val condition: String? = null,
    val specialtyId: Short? = null,
)

data class DoctorSuggestion(
    val doctorId: UUID,
    val firstName: String,
    val lastName: String,
    val specialties: List<String>,
    val nextSlotId: UUID?,
    val nextSlotStartsAt: Instant?,
    /** MATCHED_SPECIALTY, or AVAILABILITY when no specialty matched and doctors are ranked by the earliest free slot. */
    val matchedBy: String,
)

data class SuggestionResponse(val suggestions: List<DoctorSuggestion>, val note: String = "SUGGESTIONS_ONLY_THE_PATIENT_OR_MANAGER_CONFIRMS")
