package com.ta3afi.settings

import com.ta3afi.common.audit.AuditDetails
import com.ta3afi.common.audit.Audited
import com.ta3afi.common.error.BadRequestException
import com.ta3afi.users.CurrentUserService
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Pattern
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** One row per branch. A branch without a row uses these defaults (the same as the column defaults). */
data class BranchSettings(
    @field:Min(0) @field:Max(240) val gracePeriodMinutes: Int = 5,
    @field:DecimalMin("0") @field:DecimalMax("100000") val defaultLateRatePerMinute: BigDecimal = BigDecimal.ZERO,
    @field:DecimalMin("0") @field:DecimalMax("1000000") val maxDailyDeduction: BigDecimal? = null,
    @field:Pattern(regexp = "ALWAYS|BEFORE_CUTOFF|NEVER") val depositRefundPolicy: String = "BEFORE_CUTOFF",
    @field:Min(0) @field:Max(720) val cancellationCutoffHours: Int = 24,
    @field:Min(1) @field:Max(720) val reminderLeadHours: Int = 24,
    @field:Min(1) @field:Max(720) val secondReminderLeadHours: Int = 6,
    @field:DecimalMin("-90") @field:DecimalMax("90") val geofenceLat: BigDecimal? = null,
    @field:DecimalMin("-180") @field:DecimalMax("180") val geofenceLng: BigDecimal? = null,
    @field:Min(10) @field:Max(10000) val geofenceRadiusM: Int = 100,
)

@Service
class SettingsService(private val jdbc: JdbcClient, private val current: CurrentUserService) {

    @Transactional(readOnly = true)
    fun mine(): BranchSettings = of(current.user().branchId)

    fun of(branchId: UUID): BranchSettings =
        jdbc.sql("SELECT * FROM branch_settings WHERE branch_id = :b").param("b", branchId).query { rs, _ ->
            BranchSettings(
                rs.getInt("grace_period_minutes"), rs.getBigDecimal("default_late_rate_per_minute"), rs.getBigDecimal("max_daily_deduction"),
                rs.getString("deposit_refund_policy"), rs.getInt("cancellation_cutoff_hours"), rs.getInt("reminder_lead_hours"),
                rs.getInt("second_reminder_lead_hours"), rs.getBigDecimal("geofence_lat"), rs.getBigDecimal("geofence_lng"), rs.getInt("geofence_radius_m"),
            )
        }.optional().orElse(BranchSettings())

    @Transactional
    @Audited(action = "SETTINGS_CHANGED", entityType = "BRANCH_SETTINGS")
    fun update(s: BranchSettings): BranchSettings {
        if ((s.geofenceLat == null) != (s.geofenceLng == null)) throw BadRequestException("geofence-incomplete")
        val me = current.user()
        val before = of(me.branchId)
        jdbc.sql(
            """INSERT INTO branch_settings (branch_id, grace_period_minutes, default_late_rate_per_minute, max_daily_deduction, deposit_refund_policy,
                   cancellation_cutoff_hours, reminder_lead_hours, second_reminder_lead_hours, geofence_lat, geofence_lng, geofence_radius_m, updated_by)
               VALUES (:b, :grace, :rate, :cap, :policy, :cutoff, :r1, :r2, :lat, :lng, :radius, :by)
               ON CONFLICT (branch_id) DO UPDATE SET grace_period_minutes = :grace, default_late_rate_per_minute = :rate, max_daily_deduction = :cap,
                   deposit_refund_policy = :policy, cancellation_cutoff_hours = :cutoff, reminder_lead_hours = :r1, second_reminder_lead_hours = :r2,
                   geofence_lat = :lat, geofence_lng = :lng, geofence_radius_m = :radius, updated_by = :by""",
        ).param("b", me.branchId).param("grace", s.gracePeriodMinutes).param("rate", s.defaultLateRatePerMinute).param("cap", s.maxDailyDeduction)
            .param("policy", s.depositRefundPolicy).param("cutoff", s.cancellationCutoffHours).param("r1", s.reminderLeadHours)
            .param("r2", s.secondReminderLeadHours).param("lat", s.geofenceLat).param("lng", s.geofenceLng).param("radius", s.geofenceRadiusM)
            .param("by", me.id).update()
        AuditDetails.put("before", before)
        AuditDetails.put("after", s)
        return of(me.branchId)
    }
}
