package org.graphiks.kadre.win32

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks cursor readback so native resource cleanup and callback failures are checked at exit. */
class Win32CursorProcessTest {
    @BeforeTest
    fun nativeGate() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assumeTrue(System.getenv("KADRE_WIN32_INTEGRATION") == "1")
    }

    @Test
    fun systemIconsAndVisibilityAreCertifiedOnHiddenWindows() {
        runCursorScenario("cursor-state")
    }

    @Test
    fun physicalPositionIsCertifiedWithReversibleNativeOptIn() {
        assumeTrue(System.getenv("KADRE_WIN32_CURSOR_POSITION_NATIVE") == "1")
        runCursorScenario("cursor-position")
    }

    private fun runCursorScenario(scenario: String) {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java,
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            System.getProperty("java.class.path"),
            "org.graphiks.kadre.win32.Win32CursorDriverKt",
            scenario,
        )
            .redirectErrorStream(true)
            .start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val drain = Thread {
            process.inputStream.bufferedReader().forEachLine(lines::add)
        }.apply {
            name = "win32-cursor-$scenario-output"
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
        assertTrue(reaped && !process.isAlive, "could not reap the cursor scenario:\n$output")
        assertTrue(drain.isAlive.not(), "the cursor output drain did not finish:\n$output")
        assertTrue(finished, "the cursor scenario exceeded ${SCENARIO_TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the cursor scenario failed:\n$output")
        assertTrue("Exception in thread" !in output, "the cursor scenario reported an uncaught exception:\n$output")
        assertTrue("$scenario completed" in output, "the wrong cursor scenario ran:\n$output")
        assertTrue("RESULT ok" in output, "the cursor scenario never reported RESULT ok:\n$output")
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 45L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
    }
}
