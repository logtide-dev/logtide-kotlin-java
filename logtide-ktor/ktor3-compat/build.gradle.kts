// Runs the compiled logtide-ktor jar (built against Ktor 2.x) on a Ktor 3.x server.
// Separate build because Ktor 3 needs a Kotlin 2.x compiler for the test sources, while the
// library itself stays on Kotlin 1.9. The jars come from the main build (-Plogtide.jars=a;b;c).
plugins {
    kotlin("jvm") version "2.3.21"
}

repositories { mavenCentral() }

kotlin { jvmToolchain(17) }

val ktor = "3.6.3"
val otel = "1.69.0"
val jars = (findProperty("logtide.jars") as String? ?: "").split(File.pathSeparator).filter { it.isNotBlank() }

sourceSets.test {
    kotlin.srcDir("../src/test/kotlin")
    kotlin.srcDir("../../test-support/kotlin")
    resources.srcDir("../../test-support/resources")
    // LogTidePluginTest reads internal members, so it only runs in the main build
    kotlin.exclude("LogTidePluginTest.kt")
}

dependencies {
    testImplementation(files(jars))
    testImplementation("io.ktor:ktor-server-core:$ktor")
    testImplementation("io.ktor:ktor-server-test-host:$ktor")
    testImplementation("io.ktor:ktor-server-status-pages:$ktor")
    testImplementation("io.ktor:ktor-server-content-negotiation:$ktor")
    testImplementation("io.ktor:ktor-serialization-kotlinx-json:$ktor")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-sse:4.12.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation("io.opentelemetry:opentelemetry-sdk:$otel")
    // the default OTLP sender needs OkHttp 5, which clashes with the OkHttp 4 above
    testImplementation("io.opentelemetry:opentelemetry-exporter-otlp:$otel") {
        exclude(module = "opentelemetry-exporter-sender-okhttp")
    }
    testImplementation("io.opentelemetry:opentelemetry-exporter-sender-jdk:$otel")
    testImplementation(kotlin("test"))
    testImplementation("org.slf4j:slf4j-simple:2.0.9")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT }
}
