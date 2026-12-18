package io.github.silbaram.prism.api.identity

import io.github.silbaram.prism.common.rest.dto.identity.ExperimentIdentity
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
class IdentityController(private val identities: IdentityService) {
    @PostMapping("/v1/identities/resolve")
    fun resolve(@RequestBody input: Map<String, Any?>): ResponseEntity<Map<String, String>> {
        val account = input["accountId"] as? String
        val guest = input["anonymousId"] as? String
        // A mistyped or null guest must not silently create a new member identity.
        if (account == null || !ExperimentIdentity.validAccount(account) ||
            ("anonymousId" in input && (guest == null || !ExperimentIdentity.validAnonymous(guest))) ||
            input.keys.any { it != "accountId" && it != "anonymousId" }) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build()
        }
        val userId = identities.resolve(account, guest)
            ?: return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).build()
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(mapOf("userId" to userId))
    }
}
