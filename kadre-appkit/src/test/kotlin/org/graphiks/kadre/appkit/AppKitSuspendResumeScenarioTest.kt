package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks the suspend/resume characterization scenario because AppKit requires the process first thread. */
class AppKitSuspendResumeScenarioTest {
    @Test
    fun suspendResumeScenario() {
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
            "org.graphiks.kadre.appkit.AppKitSuspendResumeScenarioKt",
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
            name = "appkit-suspend-resume-scenario-output"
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
        assertTrue(reaped && !process.isAlive, "could not reap the suspend/resume scenario:\n$output")
        assertTrue(drain.isAlive.not(), "the suspend/resume scenario output drain did not finish:\n$output")
        assertTrue(finished, "the suspend/resume scenario exceeded ${SCENARIO_TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the suspend/resume scenario failed:\n$output")
        assertTrue(
            output.lineSequence().any { it.trim() == "RESULT ok" },
            "the suspend/resume scenario never reported RESULT ok:\n$output",
        )
        // The wrapper grants that the characterization path ran to completion, returned RESULT ok
        // and printed MEASURE evidence; notification-order assertions remain reserved for
        // controller review of the direct stdout evidence.
        assertTrue(
            "MEASURE " in output,
            "the suspend/resume scenario printed no MEASURE evidence:\n$output",
        )
        // Stable PASS labels for every global check: deleting or bypassing one of these checks in
        // the scenario removes its PASS line and fails this wrapper even when RESULT ok remains.
        for (label in REQUIRED_PASS_LABELS) {
            assertTrue(
                output.lineSequence().any { line ->
                    val trimmed = line.trim()
                    trimmed == "PASS  $label" || trimmed.startsWith("PASS  $label  [")
                },
                "the suspend/resume scenario never reported PASS '$label':\n$output",
            )
        }
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 75L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 10L
        val REQUIRED_PASS_LABELS = listOf(
            "no notification record contains a <record-error: marker",
            "every notification record is main-thread (startup/exit/cleanup included)",
            "every application suspend/resume callback record is main-thread",
            "long wait returned early within 500ms (noncausal timing; no cause claimed)",
            "long wait returned early with DidHide and SUSPENDED evidence present",
        )
    }
}
