package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Forks the manual opt-in hardware scenario. Without KADRE_APPKIT_GAMEPAD_HARDWARE=1 the test is
 * skipped; with it, the test only checks that the scenario ran and reported honestly — it never
 * claims hardware validation, which remains a human comparing printed events with physical presses.
 */
class AppKitGamepadHardwareScenarioTest {

    @Test
    fun hardwareScenario() {
        assumeTrue(
            System.getProperty("os.name")?.startsWith("Mac OS") == true,
            "the AppKit backend is macOS-only",
        )
        assumeTrue(
            System.getenv("KADRE_APPKIT_GAMEPAD_HARDWARE") == "1",
            "hardware scenario is manual opt-in (KADRE_APPKIT_GAMEPAD_HARDWARE=1)",
        )
        // No os.version gate here: macOS os.version is the Darwin version, not the macOS version.
        // The scenario self-gates on NSProcessInfo (macOS 13+) and reports an honest
        // RESULT skipped on an unsupported system, which the assertion below accepts.

        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java,
            "-XstartOnFirstThread",
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            System.getProperty("java.class.path"),
            "org.graphiks.kadre.appkit.AppKitGamepadHardwareScenarioKt",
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
            name = "appkit-gamepad-hardware-output"
            isDaemon = true
            start()
        }

        var finished = false
        var reaped = false
        try {
            finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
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
        println("--- hardware scenario output ---")
        println(output)
        assertTrue(reaped && !process.isAlive, "could not reap the hardware scenario:\n$output")
        assertTrue(finished, "the hardware scenario exceeded ${TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the hardware scenario failed:\n$output")
        assertTrue(
            output.lineSequence().any { line ->
                val trimmed = line.trim()
                trimmed == "RESULT ok: scenario ran; a human must compare the printed events with physical presses" ||
                    trimmed.startsWith("RESULT no-gamepad:") ||
                    trimmed.startsWith("RESULT skipped:")
            },
            "the hardware scenario reported no honest result (FAIL or missing RESULT is rejected):\n$output",
        )
    }

    private companion object {
        const val TIMEOUT_SECONDS: Long = 60L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 10L
    }
}
