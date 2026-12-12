package io.github.silbaram.prism.api

import io.github.silbaram.prism.common.rest.dto.assign.AssignmentRequest
import io.github.silbaram.prism.common.rest.dto.assign.AssignmentResponse
import io.github.silbaram.prism.common.rest.dto.conversion.ConversionRequest
import io.github.silbaram.prism.common.rest.dto.conversion.ConversionResponse
import io.github.silbaram.prism.common.rest.dto.conversion.ExposureConversionRequest
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.context.annotation.Bean
import tools.jackson.databind.json.JsonMapper
import org.springframework.boot.runApplication

@SpringBootApplication(scanBasePackages = ["io.github.silbaram.prism.api", "io.github.silbaram.prism.infrastructure"])
class PrismApiApplication {
    // Prepare the HTTP codecs before readiness. No synthetic assignments, events or database writes.
    @Bean
    fun prepareTrafficCodecs(mapper: JsonMapper) = ApplicationRunner {
        mapper.readerFor(AssignmentRequest::class.java)
        mapper.readerFor(ConversionRequest::class.java)
        mapper.readerFor(ExposureConversionRequest::class.java)
        mapper.writerFor(AssignmentResponse::class.java)
        mapper.writerFor(ConversionResponse::class.java)
    }
}

fun main(args: Array<String>) {
    runApplication<PrismApiApplication>(*args)
}
