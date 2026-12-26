package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Judges the AppKit backend from JUnit without running it here.
 *
 * AppKit gates `NSWindow` creation on `pthread_main_np()`, and a Gradle test worker runs tests on a
 * pooled thread, so a `@Test` body cannot create a window: the process would abort with
 * `NSInternalInconsistencyException`. The driver is therefore forked with `-XstartOnFirstThread`,
 * which is also how a consumer starts kadre, and this test asserts on what it reported. This JUnit
 * fork is the single conformance-driver entry point.
 */
class AppKitConformanceProcessTest {
    @Test
    fun theBackendConformsOnTheProcessMainThread() {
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
            "org.graphiks.kadre.appkit.AppKitConformanceDriverKt",
        )
            .redirectErrorStream(true)
            .start()
        val output = SynchronizedOutput()
        val drain = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine(output::add)
            } catch (error: Exception) {
                output.add("FAIL conformance output drain threw ${error::class.simpleName}: ${error.message}")
            }
        }.apply {
            name = "appkit-conformance-output"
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
        assertTrue(reaped && !process.isAlive, "could not reap the conformance driver:\n$text")
        assertTrue(drain.isAlive.not(), "the conformance driver output drain did not finish:\n$text")
        assertTrue(
            finished,
            "the conformance driver did not finish within $DRIVER_TIMEOUT_SECONDS s:\n$text",
        )
        assertEquals(0, process.exitValue(), "the driver exited ${process.exitValue()}:\n$text")
        assertTrue(
            output.hasResultOk(),
            "the driver never reported RESULT ok, so a contract assertion failed:\n$text",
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
        const val DRIVER_TIMEOUT_SECONDS: Long = 180
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5
    }
}
