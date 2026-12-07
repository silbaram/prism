package io.github.silbaram.prism.admin

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import io.github.silbaram.prism.admin.service.ResultAiProperties

@SpringBootApplication(scanBasePackages = ["io.github.silbaram.prism.admin", "io.github.silbaram.prism.infrastructure"])
@EnableConfigurationProperties(ResultAiProperties::class)
class PrismAdminApplication

fun main(args: Array<String>) {
    runApplication<PrismAdminApplication>(*args)
}
