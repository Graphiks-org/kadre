package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks the real event loop with fake layouts; no real input source is selected or modified. */
class AppKitLogicalKeyLoopScenarioTest {
    @Test
    fun loopWiringScenario() {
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
            "org.graphiks.kadre.appkit.AppKitLogicalKeyLoopScenarioKt",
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
            name = "appkit-logical-key-loop-output"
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
        println("--- logical keyboard loop scenario output ---")
        println(output)
        assertTrue(reaped && !process.isAlive, "could not reap the logical keyboard scenario:\n$output")
        assertTrue(drain.isAlive.not(), "the logical keyboard output drain did not finish:\n$output")
        assertTrue(finished, "the logical keyboard scenario exceeded ${SCENARIO_TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the logical keyboard scenario failed:\n$output")
        assertTrue(
            output.lineSequence().any { it.trim() == "RESULT ok" },
            "the logical keyboard scenario never reported RESULT ok:\n$output",
        )
        for (label in REQUIRED_PASS_LABELS) {
            assertTrue(
                output.lineSequence().any { line ->
                    val trimmed = line.trim()
                    trimmed == "PASS  $label" || trimmed.startsWith("PASS  $label  [")
                },
                "the logical keyboard scenario never reported PASS '$label':\n$output",
            )
        }
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 30L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
        val REQUIRED_PASS_LABELS = listOf(
            "real loop delivers four physical A transitions",
            "first layout logical value reaches the real event loop",
            "source switch is picked up on the next turn",
            "layout close follows window teardown",
        )
    }
}
