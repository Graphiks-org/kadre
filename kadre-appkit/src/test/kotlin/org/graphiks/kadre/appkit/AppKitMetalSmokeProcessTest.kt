package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Runs the real Metal acquisition/presentation smoke on the process main thread. */
class AppKitMetalSmokeProcessTest {
    @Test
    fun metalDrawableCanBeAcquiredAndPresented() {
        assumeTrue(
            System.getProperty("os.name")?.startsWith("Mac OS") == true,
            "the AppKit backend is macOS-only",
        )

        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java,
            "-XstartOnFirstThread",
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            System.getProperty("java.class.path"),
            "org.graphiks.kadre.appkit.AppKitMetalSmokeDriverKt",
        )
            .redirectErrorStream(true)
            .start()
        val output = SynchronizedOutput()
        val drain = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine(output::add)
            } catch (error: Exception) {
                output.add("FAIL metal smoke output drain threw ${error::class.simpleName}: ${error.message}")
            }
        }.apply {
            name = "appkit-metal-smoke-output"
            isDaemon = true
            start()
        }

        var finished = false
        var reaped = false
        try {
            finished = process.waitFor(DRIVER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            reaped = process.waitFor(CLEANUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                reaped = process.waitFor(CLEANUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
            drain.join(TimeUnit.SECONDS.toMillis(CLEANUP_TIMEOUT_SECONDS))
        }

        val text = output.text()
        assertTrue(reaped && !process.isAlive, "could not reap the Metal smoke driver:\n$text")
        assertTrue(!drain.isAlive, "the Metal smoke output drain did not finish:\n$text")
        assertTrue(
            finished,
            "the Metal smoke driver did not finish within $DRIVER_TIMEOUT_SECONDS s:\n$text",
        )
        assertEquals(0, process.exitValue(), "the Metal smoke driver exited ${process.exitValue()}:\n$text")
        assertTrue(
            output.hasResultOk(),
            "the Metal smoke driver never reported RESULT ok:\n$text",
        )
    }

    private class SynchronizedOutput {
        private val lines = Collections.synchronizedList(mutableListOf<String>())

        fun add(line: String) {
            lines += line
        }

        fun text(): String = synchronized(lines) {
            lines.joinToString(System.lineSeparator())
        }

        fun hasResultOk(): Boolean = synchronized(lines) {
            lines.any { it.trim() == "RESULT ok" }
        }
    }

    private companion object {
        const val DRIVER_TIMEOUT_SECONDS: Long = 60
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5
    }
}
