package io.github.silbaram.prism.api.qa

import io.github.silbaram.prism.common.rest.dto.qa.QaConversionRequest
import io.github.silbaram.prism.common.rest.dto.qa.QaExposureReference
import io.github.silbaram.prism.common.rest.dto.qa.QaPreviewRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/v1/qa")
class QaPreviewController(private val qa: QaPreviewService) {
    @PostMapping("/preview")
    fun preview(@RequestBody request: QaPreviewRequest) = qa.preview(request)

    @PostMapping("/exposures")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun exposure(@RequestBody reference: QaExposureReference) = qa.recordExposure(reference)

    @PostMapping("/conversions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun conversion(@RequestBody request: QaConversionRequest) = qa.recordConversion(request)
}
