import org.gradle.kotlin.dsl.getByName
import org.springframework.boot.gradle.tasks.bundling.BootJar

plugins {
    id("org.springframework.boot")
}

springBoot { buildInfo() }

tasks.getByName<BootJar>("bootJar") {
    enabled = true
    archiveFileName.set("prism-admin.jar")
}

dependencies {
    implementation(project(":prism-core"))
    implementation(project(":prism-common"))
    implementation(project(":prism-infrastructure"))
    implementation("org.apache.commons:commons-math3:3.6.1")
    implementation("com.github.ben-manes.caffeine:caffeine")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation(platform("org.springframework.ai:spring-ai-bom:2.0.3"))
    implementation("org.springframework.ai:spring-ai-anthropic")
    implementation("org.springframework.ai:spring-ai-google-genai")

    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.webjars:bootstrap:5.3.8")
    // The browser bundle in dist/echarts.min.js includes zrender and tslib.
    runtimeOnly("org.webjars.npm:echarts:6.1.0") { isTransitive = false }
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")

    testImplementation(project(":prism-api"))
    testImplementation(project(":prism-common"))
    testImplementation(project(":prism-sdk"))
    testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.2.0")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("com.h2database:h2")
}

tasks.test {
    doFirst {
        systemProperty("prism.guide.test.classpath", sourceSets["test"].runtimeClasspath.asPath)
    }
}
