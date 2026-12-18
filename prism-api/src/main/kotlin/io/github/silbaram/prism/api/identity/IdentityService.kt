package io.github.silbaram.prism.api.identity

import io.github.silbaram.prism.common.rest.dto.identity.ExperimentIdentity
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

@Service
class IdentityService(private val jdbc: JdbcTemplate) {
    /** A guest ID can belong to only one account. Never rewrite an existing assignment key. */
    fun resolve(accountId: String, anonymousId: String?): String? {
        require(ExperimentIdentity.validAccount(accountId))
        require(anonymousId == null || ExperimentIdentity.validAnonymous(anonymousId))
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(accountId.toByteArray()))
        fun existing() = jdbc.queryForList(
            "SELECT user_id FROM experiment_identities WHERE account_hash = ?", String::class.java, hash
        ).singleOrNull()

        existing()?.let { return it.takeIf { id -> anonymousId == null || id == anonymousId } }
        val candidate = anonymousId ?: "member:${UUID.randomUUID()}"
        // Both unique constraints are checked by one autocommit insert, including across API replicas.
        return try {
            jdbc.update("INSERT INTO experiment_identities (account_hash, user_id) VALUES (?, ?)", hash, candidate)
            candidate
        } catch (e: DuplicateKeyException) {
            val winner = existing()
            if (anonymousId == null) winner ?: throw e else winner?.takeIf { it == anonymousId }
        }
    }
}
