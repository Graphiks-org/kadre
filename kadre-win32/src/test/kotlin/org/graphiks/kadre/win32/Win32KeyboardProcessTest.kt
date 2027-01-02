package org.graphiks.kadre.win32

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks keyboard scenarios so native cleanup and callback failures are checked at exit. */
class Win32KeyboardProcessTest {
    @BeforeTest
    fun nativeGate() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assumeTrue(System.getenv("KADRE_WIN32_INTEGRATION") == "1")
    }

    @Test
    fun postedKeysAndFocusLossReachAHiddenWindow() {
        runScenario("posted-input", "win32-keyboard-posted-input-output", SCENARIO_TIMEOUT_SECONDS)
    }

    @Test
    fun azertyLayoutMatchesTheWindowsWitnessField() {
        assumeTrue(System.getenv("KADRE_WIN32_AZERTY_NATIVE") == "1")
        runScenario("azerty-layout", "win32-keyboard-azerty-output", AZERTY_TIMEOUT_SECONDS)
    }

    private fun runScenario(scenario: String, drainName: String, timeoutSeconds: Long) {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java,
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            System.getProperty("java.class.path"),
            "org.graphiks.kadre.win32.Win32KeyboardDriverKt",
            scenario,
        )
            .redirectErrorStream(true)
            .start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val drain = Thread {
            process.inputStream.bufferedReader().forEachLine(lines::add)
        }.apply {
            name = drainName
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
        assertTrue(reaped && !process.isAlive, "could not reap the keyboard scenario:\n$output")
        assertTrue(drain.isAlive.not(), "the keyboard output drain did not finish:\n$output")
        assertTrue(finished, "the keyboard scenario exceeded ${timeoutSeconds}s:\n$output")
        assertEquals(0, process.exitValue(), "the keyboard scenario failed:\n$output")
        assertTrue("Exception in thread" !in output, "the keyboard scenario reported an uncaught exception:\n$output")
        assertTrue("RESULT ok" in output, "the keyboard scenario never reported RESULT ok:\n$output")
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 45L
        const val AZERTY_TIMEOUT_SECONDS: Long = 150L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
    }
}
