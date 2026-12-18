package io.github.silbaram.prism.sdk

/** Only Resolved carries a key that can be used for a new evaluation. */
sealed interface IdentityResolution {
    data class Resolved(val userId: String) : IdentityResolution
    data object Conflict : IdentityResolution
    data object Unavailable : IdentityResolution
}
