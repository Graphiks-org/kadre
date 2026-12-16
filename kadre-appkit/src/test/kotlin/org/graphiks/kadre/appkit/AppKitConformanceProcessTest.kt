package org.graphiks.kadre.appkit

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Judges the AppKit backend from JUnit without running it here.
 *
 * AppKit gates `NSWindow` creation on `pthread_main_np()`, and a Gradle test worker runs tests on a
 * pooled thread, so a `@Test` body cannot create a window: the process would abort with
 * `NSInternalInconsistencyException`. The driver is therefore forked with `-XstartOnFirstThread`,
 * which is also how a consumer starts kadre, and this test asserts on what it reported.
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

        val output = StringBuilder()
        val drain = Thread {
            process.inputStream.bufferedReader().forEachLine { output.appendLine(it) }
        }
        drain.start()

        val finished = process.waitFor(DRIVER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        drain.join(TimeUnit.SECONDS.toMillis(10))

        assertTrue(finished, "the conformance driver did not finish within $DRIVER_TIMEOUT_SECONDS s")
        assertEquals(0, process.exitValue(), "the driver exited ${process.exitValue()}:\n$output")
        assertTrue(
            "RESULT ok" in output,
            "the driver never reported RESULT ok, so a contract assertion failed:\n$output",
        )
    }

    private companion object {
        const val DRIVER_TIMEOUT_SECONDS: Long = 180
    }
}
