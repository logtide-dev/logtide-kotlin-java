plugins {
    id("logtide.convention")
}

dependencies {
    implementation(project(":logtide-core"))
    testImplementation(project(":logtide-otel"))
    compileOnly(frameworks.jakarta.servlet.api)

    testImplementation(frameworks.bundles.test.jakarta)
}