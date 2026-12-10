package io.github.silbaram.prism.common.rest.dto.event

import java.util.UUID

const val PAGE_VIEW_EVENT = "page_view"
const val PAGE_VIEW_CONTEXT = "pageView"

/** Use a separate analytics session ID and application route templates. */
data class PageViewContext @JvmOverloads constructor(
    val sessionId: String,
    val path: String,
    val entryPath: String? = null,
    val referrerHost: String? = null,
    val utmSource: String? = null,
    val utmMedium: String? = null,
    val utmCampaign: String? = null
) {
    fun validate() {
        require(sessionId.length == 36 && runCatching { UUID.fromString(sessionId).toString() == sessionId }.getOrDefault(false)) {
            "Page view requires a canonical analytics session UUID"
        }
        require(validPath(path) && (entryPath == null || validPath(entryPath))) {
            "Page view paths must be app-relative paths without query strings or fragments"
        }
        require(referrerHost == null || (referrerHost.length <= 253 &&
            referrerHost.split('.').all { HOST_LABEL.matches(it) })) { "Page view referrer must be a hostname" }
        require(listOfNotNull(utmSource, utmMedium, utmCampaign).all {
            it.isNotBlank() && it.length <= 120 && it.none { char -> char.isISOControl() }
        }) { "Invalid campaign metadata" }
    }

    fun metadata(): Map<String, String> = listOf(
        "sessionId" to sessionId, "path" to path, "entryPath" to entryPath, "referrerHost" to referrerHost,
        "utmSource" to utmSource, "utmMedium" to utmMedium, "utmCampaign" to utmCampaign
    ).mapNotNull { (key, value) -> value?.let { key to it } }.toMap()

    companion object {
        private val HOST_LABEL = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
        private val FIELDS = setOf("sessionId", "path", "entryPath", "referrerHost", "utmSource", "utmMedium", "utmCampaign")

        fun fromMetadata(raw: Any?): PageViewContext {
            require(raw is Map<*, *> && raw.keys.all { it is String && it in FIELDS } && raw.values.all { it is String }) {
                "Invalid page view metadata"
            }
            fun field(key: String) = raw[key] as String?
            return PageViewContext(field("sessionId").orEmpty(), field("path").orEmpty(), field("entryPath"), field("referrerHost"),
                field("utmSource"), field("utmMedium"), field("utmCampaign")).also { it.validate() }
        }

        private fun validPath(path: String) = path.length in 1..512 && path.startsWith('/') && !path.startsWith("//") &&
            path.none { it.isISOControl() || it == '?' || it == '#' || it == '\\' }
    }
}
