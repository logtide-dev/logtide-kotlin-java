plugins {
    id("logtide.convention")
}

dependencies {
    implementation(project(":logtide-core"))
    testImplementation(project(":logtide-otel"))
    compileOnly(frameworks.spring.webmvc)
    compileOnly(frameworks.jakarta.servlet.api)

    testImplementation(frameworks.bundles.test.spring)
    testImplementation(frameworks.bundles.test.jakarta)
}