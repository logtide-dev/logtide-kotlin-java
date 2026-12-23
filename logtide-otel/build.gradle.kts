plugins {
    id("logtide.convention")
}

dependencies {
    implementation(libs.bundles.kotlin.serialization)
    implementation(project(":logtide-core"))
    api(frameworks.opentelemetry.sdk)
    // OTel 1.67+ pulls okhttp 5 through its default sender, which clashes with the okhttp 4 used by logtide-core.
    // The JDK HTTP sender has no such dependency.
    implementation(frameworks.opentelemetry.exporter.otlp) {
        exclude(group = "io.opentelemetry", module = "opentelemetry-exporter-sender-okhttp")
    }
    runtimeOnly(frameworks.opentelemetry.exporter.sender.jdk)
}
