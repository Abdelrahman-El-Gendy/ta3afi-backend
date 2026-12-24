package com.ta3afi.support

import com.ta3afi.branch.Branch
import com.ta3afi.users.Role
import com.ta3afi.users.User
import java.util.UUID

/** One branch with a logged-in manager, doctor and patient. */
class Clinic(val fx: BookingFixtures) {
    val api = fx.api
    val jdbc = fx.jdbc
    val branch: Branch = api.newBranch()
    val manager: User = api.user(branch, Role.MANAGER)
    val doctor: User = fx.doctor(branch)
    val patient: User = api.user(branch, Role.PATIENT)
    val managerToken = api.login(manager.email)
    val doctorToken = api.login(doctor.email)
    val patientToken = api.login(patient.email)
    private var hours = 100L

    fun token(user: User) = api.login(user.email)

    /** A booked appointment [hoursFromNow] ahead with the given price. */
    fun appointment(price: Int = 500, hoursFromNow: Long = hours++): UUID {
        val id = fx.book(patientToken, fx.slot(doctor, hoursFromNow))
        if (price > 0) {
            val r = api.put("/api/v1/appointments/$id/price", mapOf("price" to price), managerToken)
            check(r.response.status == 200) { "price failed: ${r.response.status} ${r.response.contentAsString}" }
        }
        return id
    }

    fun paymentStatus(appointment: UUID): String = jdbc.queryForObject("SELECT payment_status FROM appointments WHERE id = ?", String::class.java, appointment)!!
    fun amountPaid(appointment: UUID): Int = jdbc.queryForObject("SELECT amount_paid::int FROM appointments WHERE id = ?", Int::class.java, appointment)!!
    fun notifications(user: User, type: String): Int = jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = ?", Int::class.java, user.id, type)!!
}
