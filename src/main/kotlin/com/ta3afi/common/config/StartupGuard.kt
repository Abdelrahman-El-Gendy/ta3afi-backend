package com.ta3afi.common.config

import org.springframework.beans.factory.InitializingBean
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.stereotype.Component

/**
 * Outside the `local` profile the app refuses to start with a placeholder secret copied from `.env.example`
 * (those values are public).
 */
@Component
class StartupGuard(private val props: AppProperties, private val env: Environment) : InitializingBean {
    override fun afterPropertiesSet() {
        if (env.acceptsProfiles(Profiles.of("local", "test"))) return
        check(!props.jwt.secret.isPlaceholder()) { "JWT_SECRET is still the example placeholder; set a real secret" }
        check(!props.hashKey.isPlaceholder()) { "HASH_KEY is still the example placeholder; set a real secret" }
    }

    private fun String.isPlaceholder() = contains("change-me", ignoreCase = true)
}
