package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Forks the last-window-closed characterization scenario because AppKit requires the process first
 * thread. Beyond RESULT ok, this requires the stable close/reopen outcome labels so the proof runs in
 * the normal JUnit/full-check path, not only through the local direct init script.
 */
class AppKitLastWindowCloseScenarioTest {
    @Test
    fun lastWindowCloseScenario() {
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
            "org.graphiks.kadre.appkit.AppKitLastWindowCloseScenarioKt",
        )
            .redirectErrorStream(true)
            .start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val drain = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine(lines::add)
            } catch (error: Exception) {
                lines += "FAIL scenario output drain threw ${error::class.simpleName}: ${error.message}"
            }
        }.apply {
            name = "appkit-last-window-close-scenario-output"
            isDaemon = true
            start()
        }

        var finished = false
        var reaped = false
        try {
            finished = process.waitFor(SCENARIO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            reaped = process.waitFor(CLEANUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                reaped = process.waitFor(CLEANUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
            drain.join(TimeUnit.SECONDS.toMillis(CLEANUP_TIMEOUT_SECONDS))
        }

        val output = synchronized(lines) { lines.joinToString(System.lineSeparator()) }
        assertTrue(reaped && !process.isAlive, "could not reap the last-window-close scenario:\n$output")
        assertTrue(drain.isAlive.not(), "the last-window-close scenario output drain did not finish:\n$output")
        assertTrue(finished, "the last-window-close scenario exceeded ${SCENARIO_TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the last-window-close scenario failed:\n$output")
        assertTrue(
            output.lineSequence().any { it.trim() == "RESULT ok" },
            "the last-window-close scenario never reported RESULT ok:\n$output",
        )
        // The stable close/reopen outcomes are permanent assertions in the scenario; require their
        // labels so this wrapper proves them, not merely that the process ran.
        for (label in STABLE_OUTCOME_LABELS) {
            assertTrue(
                output.lineSequence().any { it.trim().startsWith("PASS") && it.contains(label) },
                "the last-window-close scenario did not report the stable outcome '$label':\n$output",
            )
        }
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 120L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 10L

        /** Stable close/reopen outcome labels asserted by the scenario (controller ruling). */
        val STABLE_OUTCOME_LABELS = listOf(
            "windowless settle leaves the Visible bit clear",
            "windowless settle delivered exactly one SUSPENDED",
            "reopen settle restores the Visible bit",
            "reopen delivered exactly one balancing RESUMED",
        )
    }
}
