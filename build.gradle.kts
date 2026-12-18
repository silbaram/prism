import io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension
import org.springframework.boot.gradle.plugin.SpringBootPlugin
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

val kotestVersion = "5.9.0"
val mockkVersion = "1.13.11"

plugins {
    id("org.springframework.boot") version "4.0.0" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
    kotlin("jvm") version "2.2.0" apply false
    kotlin("plugin.spring") version "2.2.0" apply false
    kotlin("plugin.jpa") version "2.2.0" apply false
    kotlin("kapt") version "2.2.0" apply false
}

val prismReleaseVersion = providers.gradleProperty("prismVersion").orElse("0.0.1-SNAPSHOT").get()
require(prismReleaseVersion.matches(Regex("""[0-9]+\.[0-9]+\.[0-9]+(?:[-.][A-Za-z0-9]+)*"""))) {
    "prismVersion must be a dotted version such as 1.0.0 or 1.0.0-rc.1"
}

allprojects {
    group = "io.github.silbaram.prism"
    version = prismReleaseVersion

    repositories {
        mavenCentral()
    }
}

subprojects {
    // JVM libraries do not inherit Spring compiler plugins or Spring Boot's published BOM.
    apply(plugin = "org.jetbrains.kotlin.jvm")
    if (name in setOf("prism-api", "prism-admin", "prism-infrastructure", "prism-spring-boot-starter")) {
        apply(plugin = "org.jetbrains.kotlin.plugin.spring")
        apply(plugin = "io.spring.dependency-management")
        configure<DependencyManagementExtension> {
            imports { mavenBom(SpringBootPlugin.BOM_COORDINATES) }
        }
    }

    // Dependency management populates the POM but does not export its BOM to Gradle module metadata.
    // Publish the versions used by this build for every library and both consumption variants.
    plugins.withId("maven-publish") {
        configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                versionMapping {
                    usage("java-api") { fromResolutionOf("runtimeClasspath") }
                    usage("java-runtime") { fromResolutionResult() }
                }
            }
        }
    }

    dependencies {
        "testImplementation"(platform("org.junit:junit-bom:6.0.1"))
        "testImplementation"("io.kotest:kotest-runner-junit5:$kotestVersion")
        "testImplementation"("io.kotest:kotest-assertions-core:$kotestVersion")
        "testImplementation"("io.mockk:mockk:$mockkVersion")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher:6.0.1")
    }

    // 3. 자바 및 코틀린 컴파일 옵션
    val javaVersion = 21

    tasks.withType<KotlinCompile> {
        compilerOptions {
            freeCompilerArgs.addAll(listOf("-Xjsr305=strict"))
            jvmTarget.set(JvmTarget.JVM_21)
            javaParameters.set(true)
        }
    }

    tasks.withType<JavaCompile> {
        options.encoding = "UTF-8"
    }

    configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(javaVersion))
        }
        // Toolchain을 쓰면 source/target compatibility는 보통 Toolchain을 따라가지만,
        // 명시적으로 적을 경우 버전을 맞추는 게 깔끔합니다.
        sourceCompatibility = JavaVersion.toVersion(javaVersion)
        targetCompatibility = JavaVersion.toVersion(javaVersion)
    }

    tasks.withType<Test> {
        useJUnitPlatform()
        // 테스트 스캔 최적화는 좋은 설정입니다.
        jvmArgs("-Dkotest.framework.classpath.scanning.autoscan.disable=true")
    }
}

// Distribute the exact Maven repository exercised by the independent Java consumers.
val prismDistribution = tasks.register<Zip>("prismDistribution") {
    group = "distribution"
    description = "Packages the API, Admin, database bootstrap and verified SDK repository for self-hosting"
    archiveBaseName.set("prism")
    archiveVersion.set(prismReleaseVersion)
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    dependsOn(":prism-sdk:verifySdkPublication")
    from(project(":prism-sdk").layout.buildDirectory.dir("publication-test/repository")) { into("maven") }
    from("prism-infrastructure/src/main/resources/schema.sql")
    from("docker/app-grants.sql")
    from("scripts/init-environment.py", "scripts/quickstart.py", "scripts/local_workspace.py", "scripts/first_use.py", "scripts/archive_history.py")
    from("prism-js") {
        include("package*.json", "*.js", "*.d.ts", "README.md", "example/**", "test/**")
        into("prism-js")
    }
    from("examples/checkout.py") { into("examples") }
    from("deploy/prism@.service") { into("systemd") }
    from("docs") { include("feature-http.md", "feature-http.openapi.yaml", "framework-independent-sdk.md", "order-ledger.md"); into("docs") }
    from("docs/self-hosted.md") { rename { "README.md" } }
    from("docker/docker-compose.yml") {
        rename { "compose.yaml" }
        filter { line -> line.replace("../prism-infrastructure/src/main/resources/schema.sql", "./schema.sql") }
    }
}
listOf(project(":prism-api"), project(":prism-admin")).forEach { service ->
    service.plugins.withId("org.springframework.boot") {
        prismDistribution.configure { from(service.tasks.named("bootJar")) { into("lib") } }
    }
}
