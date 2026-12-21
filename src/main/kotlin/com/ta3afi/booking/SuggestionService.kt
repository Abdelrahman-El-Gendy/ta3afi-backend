package com.ta3afi.booking

import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.persistence.db
import com.ta3afi.common.persistence.instant
import com.ta3afi.common.persistence.uuid
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.users.CurrentUserService
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

data class MatchQuery(val branchId: UUID, val condition: String, val specialtyId: Short?, val from: Instant, val to: Instant, val limit: Int)

/** Suggests doctors for a described condition. The AI implementation of Phase 5 replaces the rule-based one behind this interface. */
interface DoctorMatcher {
    fun suggest(query: MatchQuery): List<DoctorSuggestion>
}

/**
 * Simple rules: keywords in the patient's text (English and Arabic) point to specialties; doctors of those
 * specialties with free slots in the window come first, earliest slot first. With no keyword match (or no such
 * doctor) every doctor with free slots is ranked by availability. It only suggests: nothing is booked.
 */
@Component
class RuleBasedDoctorMatcher(private val jdbc: JdbcClient) : DoctorMatcher {

    override fun suggest(query: MatchQuery): List<DoctorSuggestion> {
        val specialtyIds: List<Short> = query.specialtyId?.let { listOf(it) } ?: matchSpecialties(query.condition)
        if (specialtyIds.isNotEmpty()) {
            val matched = rank(query, specialtyIds)
            if (matched.isNotEmpty()) return matched.map { it.copy(matchedBy = "MATCHED_SPECIALTY") }
        }
        return rank(query, emptyList()).map { it.copy(matchedBy = "AVAILABILITY") }
    }

    private fun matchSpecialties(condition: String): List<Short> {
        val text = condition.lowercase()
        if (text.isBlank()) return emptyList()
        val scores = KEYWORDS.mapValues { (_, words) -> words.count { it in text } }.filterValues { it > 0 }
        if (scores.isEmpty()) return emptyList()
        val byCode = jdbc.sql("SELECT id, code FROM specialties WHERE is_active AND code IN (:codes)").param("codes", scores.keys)
            .query { rs, _ -> rs.getString("code") to rs.getShort("id") }.list().toMap()
        return scores.entries.sortedByDescending { it.value }.mapNotNull { byCode[it.key] }
    }

    private fun rank(q: MatchQuery, specialtyIds: List<Short>): List<DoctorSuggestion> {
        val sql = StringBuilder(
            """SELECT u.id, u.first_name, u.last_name, ns.id AS slot_id, ns.starts_at,
                      COALESCE((SELECT string_agg(sp.code, ',' ORDER BY ds.is_primary DESC, sp.code) FROM doctor_specialties ds JOIN specialties sp ON sp.id = ds.specialty_id WHERE ds.doctor_id = u.id), '') AS specialty_codes
               FROM users u
               JOIN LATERAL (SELECT s.id, s.starts_at FROM slots s WHERE s.doctor_id = u.id AND s.status = 'OPEN' AND s.starts_at > now()
                               AND s.starts_at >= :from AND s.starts_at < :to
                               AND NOT EXISTS (SELECT 1 FROM waiting_list w WHERE w.offered_slot_id = s.id AND w.status = 'OFFERED' AND w.offer_expires_at > now())
                             ORDER BY s.starts_at LIMIT 1) ns ON TRUE
               WHERE u.branch_id = :b AND u.role = 'DOCTOR' AND u.status = 'VERIFIED' AND u.deleted_at IS NULL""",
        )
        if (specialtyIds.isNotEmpty()) sql.append(" AND EXISTS (SELECT 1 FROM doctor_specialties ds WHERE ds.doctor_id = u.id AND ds.specialty_id IN (:sp))")
        sql.append(" ORDER BY ns.starts_at, u.id LIMIT :limit")
        var stmt = jdbc.sql(sql.toString()).param("from", q.from.db()).param("to", q.to.db()).param("b", q.branchId).param("limit", q.limit)
        if (specialtyIds.isNotEmpty()) stmt = stmt.param("sp", specialtyIds)
        return stmt.query { rs, _ ->
            DoctorSuggestion(
                rs.uuid("id")!!, rs.getString("first_name"), rs.getString("last_name"),
                rs.getString("specialty_codes").split(',').filter { it.isNotBlank() }, rs.uuid("slot_id"), rs.instant("starts_at"), "AVAILABILITY",
            )
        }.list()
    }

    companion object {
        /** Lower-case fragments, English and Arabic, per specialty code. Substring match, so Arabic inflections still hit. */
        val KEYWORDS: Map<String, List<String>> = mapOf(
            "ORTHOPEDIC" to listOf("back", "spine", "knee", "hip", "shoulder", "bone", "fracture", "joint", "neck", "disc", "ظهر", "عمود", "ركبة", "ركبه", "كتف", "عظم", "كسر", "مفصل", "رقبة", "رقبه", "فقرات", "ديسك"),
            "NEUROLOGICAL" to listOf("nerve", "stroke", "paralysis", "numb", "tingling", "sciatica", "parkinson", "عصب", "جلطة", "جلطه", "شلل", "تنميل", "تنمل", "عرق النسا", "رعشة"),
            "SPORTS_INJURY" to listOf("sport", "sprain", "ligament", "athlete", "running", "football", "tendon", "رياض", "التواء", "رباط", "ملعب", "كرة", "وتر"),
            "PEDIATRIC" to listOf("child", "kid", "baby", "infant", "toddler", "طفل", "اطفال", "أطفال", "رضيع", "ابني", "ابنتي"),
            "GERIATRIC" to listOf("elderly", "aging", "balance", "falls", "arthritis", "كبير السن", "مسن", "توازن", "خشونة"),
            "CARDIOPULMONARY" to listOf("breath", "lung", "heart", "chest", "asthma", "cardiac", "تنفس", "رئة", "رئه", "قلب", "صدر", "ربو"),
            "WOMENS_HEALTH" to listOf("pregnan", "postnatal", "pelvic", "prenatal", "حمل", "ولادة", "ولاده", "حوض", "نسائ"),
            "POST_SURGICAL" to listOf("surgery", "post-op", "postop", "operation", "surgical", "جراح", "عملية", "عمليه"),
            "PAIN_MANAGEMENT" to listOf("pain", "chronic", "ache", "sore", "ألم", "الم", "مزمن", "وجع"),
        )
    }
}

@Service
class SuggestionService(
    private val matcher: DoctorMatcher,
    private val current: CurrentUserService,
    private val props: AppProperties,
) {
    /** Never books anything and never stores the condition text. */
    @Transactional(readOnly = true)
    fun suggest(req: SuggestionRequest): SuggestionResponse {
        val me = current.user()
        val condition = req.condition?.trim().orEmpty()
        if (condition.isEmpty() && req.specialtyId == null) throw BadRequestException("describe-condition")
        val now = Instant.now()
        val list = matcher.suggest(
            MatchQuery(me.branchId, condition, req.specialtyId, now, now.plusSeconds(props.booking.suggestionWindowDays * 86400L), props.booking.maxSuggestions),
        )
        return SuggestionResponse(list)
    }
}
