package io.github.silbaram.prism.admin

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import io.github.silbaram.prism.admin.service.ResultAiProperties

@SpringBootApplication(scanBasePackages = ["io.github.silbaram.prism.admin", "io.github.silbaram.prism.infrastructure"])
@EnableConfigurationProperties(ResultAiProperties::class)
class PrismAdminApplication

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--hash-password"))) {
        val password = System.console()?.readPassword("Password: ")?.concatToString() ?: readln()
        require(password.isNotBlank() && password.toByteArray().size <= 72) { "Enter a password of 1–72 UTF-8 bytes" }
        println(BCryptPasswordEncoder().encode(password))
        return
    }
    runApplication<PrismAdminApplication>(*args)
}
