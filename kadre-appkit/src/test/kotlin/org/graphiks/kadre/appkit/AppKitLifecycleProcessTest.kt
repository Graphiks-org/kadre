package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks each lifecycle scenario because native windows require the process first thread. */
class AppKitLifecycleProcessTest {
    @Test
    fun normalExitClosesRemainingWindows() {
        runScenario("normal")
    }

    @Test
    fun exceptionalExitClosesRemainingWindowsAndRunsOnExit() {
        runScenario("exception")
    }

    @Test
    fun creationAfterExitIsRefused() {
        runScenario("late-create")
    }

    @Test
    fun cleanupFailureIsSuppressedIntoTheApplicationFailure() {
        runScenario("exception-with-cleanup-failure")
    }

    @Test
    fun preStartObserverFailureIsSuppressedIntoTheStartupFailure() {
        runScenario("pre-start-observer-failure")
    }

    private fun runScenario(scenario: String) {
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
            "org.graphiks.kadre.appkit.AppKitLifecycleDriverKt",
            scenario,
        )
            .redirectErrorStream(true)
            .start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val drain = Thread {
            process.inputStream.bufferedReader().forEachLine(lines::add)
        }.apply {
            name = "appkit-lifecycle-$scenario-output"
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
        assertTrue(reaped && !process.isAlive, "could not reap the $scenario scenario:\n$output")
        assertTrue(drain.isAlive.not(), "the $scenario output drain did not finish:\n$output")
        assertTrue(finished, "the $scenario scenario exceeded ${SCENARIO_TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the $scenario scenario failed:\n$output")
        assertTrue("RESULT ok" in output, "the $scenario scenario never reported RESULT ok:\n$output")
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 30L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
    }
}
