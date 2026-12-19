package com.ta3afi.specialties

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class SpecialtyService(private val jdbc: JdbcTemplate) {
    @Transactional(readOnly = true)
    fun active(): List<SpecialtyResponse> = jdbc.query(
        "SELECT id, code, name_en, name_ar FROM specialties WHERE is_active ORDER BY name_en",
    ) { rs, _ -> SpecialtyResponse(rs.getShort(1), rs.getString(2), rs.getString(3), rs.getString(4)) }
}
