package com.ta3afi.users

import com.ta3afi.common.error.ApiException
import com.ta3afi.common.security.CurrentUser
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** Resolves the authenticated caller (from the token) to a live user row, and scopes managers to their branch. */
@Component
class CurrentUserService(private val users: UserRepository) {
    fun id(): UUID = CurrentUser.id() ?: throw ApiException(HttpStatus.UNAUTHORIZED, "unauthorized")

    /**
     * The access token alone is not enough: the account must still exist and be VERIFIED, so a suspended or
     * removed user (a manager included) loses access at once instead of when the token expires.
     */
    fun user(): User = users.findByIdAndDeletedAtIsNull(id())?.takeIf { it.status == UserStatus.VERIFIED }
        ?: throw ApiException(HttpStatus.UNAUTHORIZED, "unauthorized")

    /** Loads a user that must belong to the caller's branch; otherwise 404 (never reveal other branches). */
    fun inMyBranch(userId: UUID): User {
        val me = user()
        return users.findByIdAndDeletedAtIsNull(userId)?.takeIf { it.branchId == me.branchId }
            ?: throw com.ta3afi.common.error.NotFoundException("user")
    }
}
