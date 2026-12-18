package io.github.silbaram.prism.common.rest.dto.identity

import java.util.UUID

/** Only trusted application servers may mint guest IDs or assert account ownership. */
object ExperimentIdentity {
    private const val UUID_V4 = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"
    private val guest = Regex("anon:$UUID_V4")
    private val member = Regex("member:$UUID_V4")
    private val account = Regex("[A-Za-z0-9_-]{1,128}")

    @JvmStatic fun newAnonymousId() = "anon:${UUID.randomUUID()}"
    fun validAccount(value: String) = account.matches(value)
    fun validAnonymous(value: String) = guest.matches(value)
    fun validResolution(value: String, anonymousId: String?) =
        if (anonymousId != null) value == anonymousId else guest.matches(value) || member.matches(value)
}
