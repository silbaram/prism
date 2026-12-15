package io.github.silbaram.prism.api

import io.github.silbaram.prism.common.rest.dto.assign.AssignmentRequest
import io.github.silbaram.prism.common.rest.dto.assign.AssignmentResponse
import io.github.silbaram.prism.common.rest.dto.conversion.ConversionRequest
import io.github.silbaram.prism.common.rest.dto.conversion.ConversionResponse
import io.github.silbaram.prism.common.rest.dto.conversion.ExposureConversionRequest
import io.github.silbaram.prism.api.traffic.AssignmentLimits
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.context.annotation.Bean
import tools.jackson.databind.json.JsonMapper
import org.springframework.boot.runApplication

@EnableConfigurationProperties(AssignmentLimits::class)
@SpringBootApplication(scanBasePackages = ["io.github.silbaram.prism.api", "io.github.silbaram.prism.infrastructure"])
class PrismApiApplication {
    // Parse and serialize actual wire shapes before readiness. Never call the use cases or persist a visit.
    @Bean
    fun prepareTrafficCodecs(mapper: JsonMapper) = ApplicationRunner {
        fun prepareReader(sample: Any) {
            mapper.readValue(mapper.writeValueAsBytes(sample), sample.javaClass)
        }
        val variants = setOf("A", "B")
        prepareReader(AssignmentRequest("u", "e", variants))
        prepareReader(ConversionRequest("e", "u", "goal", variants))
        prepareReader(ExposureConversionRequest("u", "e", "goal", 1, "A", variants))
        mapper.writeValueAsBytes(AssignmentResponse("u", "e", "A", "0000", "", remoteImpressionId = 1))
        mapper.writeValueAsBytes(ConversionResponse("u", "e", "goal", "A", "0000", ""))
    }
}

fun main(args: Array<String>) {
    runApplication<PrismApiApplication>(*args)
}
