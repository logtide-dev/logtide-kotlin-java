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

// The compiled jar must also run on Ktor 3 (see ktor3-compat/build.gradle.kts)
val ktor3Compat by tasks.registering(Exec::class) {
    group = "verification"
    description = "Runs the tracing tests against the compiled jars on a Ktor 3 server"
    val jars = listOf(":logtide-core", ":logtide-otel", ":logtide-ktor").map { project(it).tasks.named<Jar>("jar") }
    dependsOn(jars)
    val wrapper = rootProject.file(if (System.getProperty("os.name").lowercase().contains("win")) "gradlew.bat" else "gradlew")
    inputs.files(jars.map { it.flatMap { j -> j.archiveFile } })
    inputs.files(fileTree("ktor3-compat") { exclude("build/**", ".gradle/**") })
    inputs.dir("src/test/kotlin")
    workingDir = projectDir
    val jarPaths = jars.map { it.get().archiveFile.get().asFile.absolutePath }.joinToString(File.pathSeparator)
    commandLine(wrapper.absolutePath, "-p", "ktor3-compat", "test", "-Plogtide.jars=$jarPaths", "--console=plain", "--no-configuration-cache")
}

tasks.named("check") { dependsOn(ktor3Compat) }
