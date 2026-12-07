package io.github.silbaram.prism.admin.controller.dto

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import org.springframework.web.util.UriComponentsBuilder

data class ExperimentListContext(
    val page: Int? = null,
    val size: Int? = null,
    val keyword: String? = null,
    val status: ExperimentStatus? = null
) {
    fun listUrl(): String = url("/admin/experiments", "page", "size", "keyword", "status")

    fun keepList(path: String): String = url(path, "listPage", "listSize", "listKeyword", "listStatus")

    private fun url(path: String, pageName: String, sizeName: String, keywordName: String, statusName: String): String {
        val values = mapOf(
            pageName to page?.takeIf { it > 0 },
            sizeName to size?.takeIf { it in 1..100 && it != 10 },
            keywordName to keyword?.takeIf { it.isNotBlank() },
            statusName to status?.name
        ).filterValues { it != null }
        val builder = UriComponentsBuilder.fromPath(path)
        values.keys.forEach { builder.queryParam(it, "{$it}") }
        return builder.encode().buildAndExpand(values).toUriString()
    }
}
