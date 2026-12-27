package com.xmlcalabash.app.test

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class VersionOutputTest {
    private val expectedNotice =
        "This is an unofficial fork of XML Calabash by Norm Tovey-Walsh, https://xmlcalabash.com/, not affiliated with or endorsed by the original project."

    @TempDir
    lateinit var tempDir: Path

    private fun runCli(name: String, vararg args: String): String {
        val outputFile = tempDir.resolve("$name.log")
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val command = listOf(javaBin, "-Xmx512m", "-cp", classpath, "com.xmlcalabash.app.Main") + args
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(outputFile.toFile())
            .start()
        val finished = process.waitFor(60, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        val output = if (Files.exists(outputFile)) {
            Files.readString(outputFile, StandardCharsets.UTF_8)
        } else {
            ""
        }
        assertTrue(finished, "CLI timed out: $output")
        assertEquals(0, process.exitValue(), "CLI exited with ${process.exitValue()}: $output")
        return output
    }

    @Test
    fun infoVersionIncludesForkIdentityAndNotice() {
        val output = runCli("info-version", "info", "version")
        val lines = output.lines()
        assertTrue(
            lines.any { it.startsWith("XML Calabash (Cartavelio fork) version 3.0.54 (build ") },
            output
        )
        assertTrue(expectedNotice in lines, output)
    }

    @Test
    fun infoVersionDebugIncludesForkFieldsAndNotice() {
        val output = runCli("info-version-debug", "info", "version", "--debug")
        val lines = output.lines().toSet()
        assertTrue("PRODUCT_NAME=XML Calabash (Cartavelio fork)" in lines, output)
        assertTrue("VERSION=3.0.54" in lines, output)
        assertTrue("VENDOR_NAME=Cartavelio" in lines, output)
        assertTrue("VENDOR_URI=https://github.com/cartavelio/xmlcalabash3" in lines, output)
        assertTrue("FORK_NOTICE=$expectedNotice" in lines, output)
    }
}
