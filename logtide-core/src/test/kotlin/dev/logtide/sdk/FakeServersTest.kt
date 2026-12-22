package dev.logtide.sdk

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** A fake server that accepts anything proves nothing about what is sent. */
class FakeServersTest {

    @Test
    fun `every fake LogTide server of every module applies the server rules`() {
        val root = File(System.getProperty("user.dir")).parentFile
        val bare = root.listFiles { file -> file.name.startsWith("logtide-") }!!
            .flatMap { File(it, "src/test").walk().filter { file -> file.extension == "kt" }.toList() }
            .filter { it.name != "FakeServersTest.kt" }
            .flatMap { file ->
                file.readLines()
                    .filter { "MockWebServer" + "()" in it && "// provider fake" !in it }
                    .map { "${file.name}: ${it.trim()}" }
            }
        assertEquals(emptyList(), bare, "use logtideServer()")
    }
}
