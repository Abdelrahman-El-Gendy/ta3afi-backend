package com.ta3afi.seed

import com.ta3afi.branch.Branch
import com.ta3afi.branch.BranchRepository
import com.ta3afi.common.audit.AuditLogWriter
import com.ta3afi.common.config.AppProperties
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * One-time creation of the first MANAGER (core rules, section 3). Never reachable from public signup.
 * Runs only when SEED_ENABLED=true; does nothing if a manager already exists, so it is safe to leave on once.
 * Credentials come from environment variables only; the password hash is never stored in the repo.
 */
@Component
class ManagerSeed(
    private val props: AppProperties,
    private val branches: BranchRepository,
    private val jdbc: JdbcTemplate,
    private val encoder: PasswordEncoder,
    private val audit: AuditLogWriter,
    private val tx: TransactionTemplate,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        val seed = props.seed
        if (!seed.enabled) return
        require(seed.managerEmail.isNotBlank() && seed.managerPassword.length >= com.ta3afi.auth.PASSWORD_MIN && seed.branchName.isNotBlank()) {
            "Seeding needs SEED_BRANCH_NAME, SEED_MANAGER_EMAIL and SEED_MANAGER_PASSWORD (min 12 chars)"
        }
        tx.executeWithoutResult {
            val existing = jdbc.queryForObject("SELECT count(*) FROM users WHERE role = 'MANAGER' AND deleted_at IS NULL", Long::class.java) ?: 0L
            if (existing > 0) {
                log.info("Manager seed skipped: a manager already exists")
                return@executeWithoutResult
            }
            val branch = branches.findFirstByDeletedAtIsNullOrderByCreatedAtAsc()
                // flush: the user row is inserted with JDBC in the same transaction and must see the branch
                ?: branches.saveAndFlush(Branch(name = seed.branchName))
            val userId = UUID.randomUUID()
            jdbc.update(
                """
                INSERT INTO users (id, branch_id, role, status, email, password_hash, first_name, last_name, preferred_locale, email_verified_at)
                VALUES (?, ?, 'MANAGER', 'VERIFIED', ?, ?, ?, ?, 'ar', now())
                """.trimIndent(),
                userId, branch.id, seed.managerEmail.trim(), encoder.encode(seed.managerPassword),
                seed.managerFirstName, seed.managerLastName,
            )
            audit.write(branch.id, null, "MANAGER_SEEDED", "USER", userId.toString())
            log.info("First manager created (id={})", userId)
        }
    }
}
