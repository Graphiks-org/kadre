package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Forks each gamepad loop scenario because the real AppKit event loop requires the process first
 * thread. The gamepad side is fake-native: no controller hardware is involved or claimed.
 */
class AppKitGamepadLoopProcessTest {

    @Test
    fun wiringScenario() {
        runScenario("wiring", timeoutSeconds = 90L)
    }

    @Test
    fun gatePre13Scenario() {
        runScenario("gate-pre13", timeoutSeconds = 60L)
    }

    @Test
    fun waitWakeScenario() {
        runScenario("wait-wake", timeoutSeconds = 40L)
    }

    @Test
    fun waitUntilWakeScenario() {
        runScenario("waituntil-wake", timeoutSeconds = 40L)
    }

    private fun runScenario(scenario: String, timeoutSeconds: Long) {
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
            "org.graphiks.kadre.appkit.AppKitGamepadLoopDriverKt",
            scenario,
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
            name = "appkit-gamepad-loop-$scenario-output"
            isDaemon = true
            start()
        }

        var finished = false
        var reaped = false
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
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
        // Preserve the driver's verify journal in the test output so the teardown ordering and
        // snapshot evidence stays reviewable even when every check passes.
        println("--- scenario $scenario driver output ---")
        println(output)
        assertTrue(reaped && !process.isAlive, "could not reap the $scenario scenario:\n$output")
        assertTrue(
            finished,
            "the $scenario scenario exceeded ${timeoutSeconds}s:\n$output",
        )
        assertEquals(0, process.exitValue(), "the $scenario scenario failed:\n$output")
        assertTrue(
            output.lineSequence().any { it.trim() == "RESULT ok" },
            "the $scenario scenario never reported RESULT ok:\n$output",
        )
    }

    private companion object {
        const val CLEANUP_TIMEOUT_SECONDS: Long = 10L
    }
}
