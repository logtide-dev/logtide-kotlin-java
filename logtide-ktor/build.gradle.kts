plugins {
    id("logtide.convention")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":logtide-core"))
    testImplementation(project(":logtide-otel"))
    compileOnly(frameworks.ktor.server.core)

    testImplementation(frameworks.bundles.test.ktor)
}