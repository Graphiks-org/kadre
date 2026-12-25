package org.graphiks.kadre.win32

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks each Win32 geometry scenario so native cleanup is verified at process exit. */
class Win32WindowGeometryProcessTest {
    @BeforeTest
    fun nativeGate() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assumeTrue(System.getenv("KADRE_WIN32_INTEGRATION") == "1")
    }

    @Test
    fun runtimeResizeUpdatesLogicalAndDrawableGeometry() {
        runScenario("runtime-resize")
    }

    @Test
    fun chromeRequestsApplyToTheNativeWindow() {
        runScenario("chrome")
    }

    @Test
    fun creationChromeAttributesAreApplied() {
        runScenario("creation-chrome")
    }

    @Test
    fun dpiMessageUpdatesScaleAndDrawableGeometry() {
        runScenario("dpi-change")
    }

    @Test
    fun outOfRangeLimitsReturnInvalid() {
        runScenario("invalid-limits")
    }

    private fun runScenario(scenario: String) {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java,
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            System.getProperty("java.class.path"),
            "org.graphiks.kadre.win32.Win32WindowGeometryDriverKt",
            scenario,
        )
            .redirectErrorStream(true)
            .start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val drain = Thread {
            process.inputStream.bufferedReader().forEachLine(lines::add)
        }.apply {
            name = "win32-geometry-$scenario-output"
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
        assertTrue("Exception in thread" !in output, "the $scenario scenario reported an uncaught exception:\n$output")
        assertTrue("RESULT ok" in output, "the $scenario scenario never reported RESULT ok:\n$output")
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 30L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
    }
}
