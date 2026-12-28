package com.ta3afi.common.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Instant

/** The official time of attendance is the server's. An interface only so tests can choose "now". */
fun interface ServerTime {
    fun now(): Instant
}

@Configuration
class ServerTimeConfig {
    @Bean
    fun serverTime() = ServerTime { Instant.now() }
}
