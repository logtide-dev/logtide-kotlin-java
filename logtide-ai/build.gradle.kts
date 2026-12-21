plugins {
    id("logtide.convention")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":logtide-core"))
    implementation(project(":logtide-otel"))
    implementation(libs.bundles.kotlin.serialization)
    // The provider clients are optional: applications bring their own
    compileOnly(frameworks.openai.java.core)
    compileOnly(frameworks.anthropic.java.core)

    testImplementation(frameworks.openai.java)
    testImplementation(frameworks.anthropic.java)
}

// The clients bring a newer kotlin-stdlib than this compiler can read. Compile against ours;
// at runtime (tests included) the newer one is used, as in an application.
val kotlinVersion = libs.versions.kotlin.get()
configurations.matching { it.name.endsWith("ompileClasspath") }.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin") useVersion(kotlinVersion)
    }
}
