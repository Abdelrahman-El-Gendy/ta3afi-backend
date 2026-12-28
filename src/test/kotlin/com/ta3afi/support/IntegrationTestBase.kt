package com.ta3afi.support

import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer

/** Real PostgreSQL 16 and Redis 7 (Testcontainers). Started once per JVM, shared by all integration tests. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestBeans::class)
abstract class IntegrationTestBase {
    companion object {
        internal const val REDIS_PASSWORD = "test-redis"

        private val postgres = PostgreSQLContainer("postgres:16").apply { start() }
        internal val redis = GenericContainer("redis:7-alpine")
            .withCommand("redis-server", "--requirepass", REDIS_PASSWORD)
            .withExposedPorts(6379)
            .apply { start() }

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.data.redis.host", redis::getHost)
            registry.add("spring.data.redis.port") { redis.getMappedPort(6379) }
            registry.add("spring.data.redis.password") { REDIS_PASSWORD }
            registry.add("ta3afi.jwt.secret") { "test-secret-test-secret-test-secret-123456" }
            registry.add("ta3afi.hash-key") { "test-hash-key-test-hash-key-test-hash-1234" }
            registry.add("ta3afi.encryption-key") { "dGVzdC1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyEhISE=" }
            registry.add("ta3afi.paymob.hmac-secret") { "test-paymob-hmac" }
            registry.add("ta3afi.paymob.integration-ids") { "1" }
            registry.add("ta3afi.cors.allowed-origins") { "http://localhost:3000" }
        }
    }
}
