package com.ta3afi.payments

/**
 * The manager's setting governs deposits the patient forfeits by cancelling. Other money on a cancelled appointment,
 * and every cancellation made by the center, is refundable.
 * [a] is the appointment, [s] its slot and [p] the payment in the surrounding query.
 */
internal fun refundableSql(a: String = "a", s: String = "s", p: String = "p") = """
    $a.status = 'CANCELLED' AND $p.status = 'SUCCEEDED' AND $p.kind <> 'REFUND' AND (
        $p.kind <> 'DEPOSIT' OR $a.cancelled_by IS DISTINCT FROM $a.patient_id OR $s.starts_at IS NULL OR $p.paid_at > $a.cancelled_at
        -- The center disrupted it at some point, whether or not it was moved to a new slot afterwards.
        OR EXISTS (SELECT 1 FROM appointment_events e WHERE e.appointment_id = $a.id AND 'REASSIGN_NEEDED' IN (e.from_status, e.to_status))
        OR COALESCE((SELECT deposit_refund_policy FROM branch_settings x WHERE x.branch_id = $a.branch_id), 'BEFORE_CUTOFF') = 'ALWAYS'
        OR (COALESCE((SELECT deposit_refund_policy FROM branch_settings x WHERE x.branch_id = $a.branch_id), 'BEFORE_CUTOFF') = 'BEFORE_CUTOFF'
            AND $a.cancelled_at <= $s.starts_at - COALESCE((SELECT cancellation_cutoff_hours FROM branch_settings x WHERE x.branch_id = $a.branch_id), 24) * interval '1 hour')
    )"""

/** The part of a payment that has not been refunded. */
private fun heldSql(p: String) =
    "$p.amount - COALESCE((SELECT SUM(r.amount) FROM payments r WHERE r.refund_of_payment_id = $p.id AND r.status = 'SUCCEEDED'), 0)"

/**
 * The patient meant to pay once: [p] arrived after another online payment that is still held, and either the gateway
 * charged that order again, or the two checkouts were open together (the older one was paid after the newer was opened).
 * A second charge carries its order id with a `#` suffix.
 */
internal fun duplicateSql(p: String = "p") = """
    $p.method = 'ONLINE' AND $p.kind <> 'REFUND' AND $p.status = 'SUCCEEDED' AND EXISTS (
        SELECT 1 FROM payments o WHERE o.appointment_id = $p.appointment_id AND o.method = 'ONLINE' AND o.kind <> 'REFUND' AND o.status = 'SUCCEEDED'
            AND (o.paid_at, o.receipt_no) < ($p.paid_at, $p.receipt_no) AND ${heldSql("o")} > 0
            AND (split_part(o.gateway_order_id, '#', 1) = split_part($p.gateway_order_id, '#', 1)
                OR (o.gateway_order_id NOT LIKE '%#%' AND $p.gateway_order_id NOT LIKE '%#%'
                    AND CASE WHEN o.receipt_no < $p.receipt_no THEN o.paid_at > $p.created_at ELSE $p.paid_at > o.created_at END))
    )"""

/**
 * One row per successful payment matching [where] (on payments p and appointments a):
 * `remaining` is what has not been refunded; `owed_in_full` says all of it goes back (cancellation rules, or a duplicate);
 * `spare` is the money above the price that those rows do not already account for; and
 * `newer_others` is what newer rows outside the policy could take of that spare money.
 */
internal fun refundStateSql(where: String) = """
    SELECT o.id, o.remaining, o.owed_in_full,
        o.above_price - COALESCE(SUM(o.remaining) FILTER (WHERE o.owed_in_full) OVER (PARTITION BY o.appointment_id), 0) AS spare,
        COALESCE(SUM(o.remaining) FILTER (WHERE NOT o.owed_in_full)
            OVER (PARTITION BY o.appointment_id ORDER BY o.receipt_no DESC ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) AS newer_others
    FROM (
        SELECT p.id, p.appointment_id, p.receipt_no, a.amount_paid - a.price AS above_price, COALESCE((${duplicateSql()}) OR (${refundableSql()}), false) AS owed_in_full,
            ${heldSql("p")} AS remaining
        FROM payments p JOIN appointments a ON a.id = p.appointment_id LEFT JOIN slots s ON s.id = a.slot_id
        WHERE p.kind <> 'REFUND' AND p.status = 'SUCCEEDED' AND $where
    ) o"""
