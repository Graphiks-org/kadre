package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks each AppKit scenario because native windows require the process first thread. */
class AppKitNativeScenariosTest {
    @Test
    fun activationScenario() {
        runScenario("activation", ACTIVATION_TIMEOUT_SECONDS)
    }

    @Test
    fun activeLoopRefusalScenario() {
        runScenario("active-loop-refusal", ACTIVE_LOOP_REFUSAL_TIMEOUT_SECONDS)
    }

    @Test
    fun activeLoopNestedScenario() {
        runScenario("active-loop-nested", ACTIVE_LOOP_NESTED_TIMEOUT_SECONDS)
    }

    @Test
    fun activeLoopSequentialScenario() {
        runScenario("active-loop-sequential", ACTIVE_LOOP_SEQUENTIAL_TIMEOUT_SECONDS)
    }

    @Test
    fun wakeScenario() {
        runScenario("wake", WAKE_TIMEOUT_SECONDS)
    }

    @Test
    fun programmaticCreateWaitScenario() {
        runScenario("programmatic-create-wait", PROGRAMMATIC_CREATE_WAIT_TIMEOUT_SECONDS)
    }

    @Test
    fun programmaticCreateWaitUntilScenario() {
        runScenario("programmatic-create-waituntil", PROGRAMMATIC_CREATE_WAITUNTIL_TIMEOUT_SECONDS)
    }

    @Test
    fun programmaticWakeWaitScenario() {
        runScenario("programmatic-wake-wait", PROGRAMMATIC_WAKE_WAIT_TIMEOUT_SECONDS)
    }

    @Test
    fun programmaticWakeWaitUntilScenario() {
        runScenario("programmatic-wake-waituntil", PROGRAMMATIC_WAKE_WAITUNTIL_TIMEOUT_SECONDS)
    }

    @Test
    fun programmaticRequestThreadScenario() {
        runScenario("programmatic-request-thread", PROGRAMMATIC_REQUEST_THREAD_TIMEOUT_SECONDS)
    }

    @Test
    fun waitNoSpinRedrawScenario() {
        runScenario("wait-no-spin-redraw", WAIT_NO_SPIN_REDRAW_TIMEOUT_SECONDS)
    }

    @Test
    fun waitUntilDeadlineWakeScenario() {
        runScenario("waituntil-deadline-wake", WAITUNTIL_DEADLINE_WAKE_TIMEOUT_SECONDS)
    }

    @Test
    fun inputScenario() {
        runScenario(
            "input",
            INPUT_TIMEOUT_SECONDS,
            "logical A follows the current layout and is stable across release",
        )
    }

    @Test
    fun fullscreenScenario() {
        runScenario("fullscreen", FULLSCREEN_TIMEOUT_SECONDS)
    }

    @Test
    fun inputBurstScenario() {
        runScenario("input-burst", INPUT_BURST_TIMEOUT_SECONDS)
    }

    @Test
    fun pumpBurstScenario() {
        runScenario(
            "pump-burst",
            PUMP_BURST_TIMEOUT_SECONDS,
            "pump burst 257 events arrive intact and in order",
            "pump burst 512 events arrive intact and in order",
        )
    }

    @Test
    fun fullscreenRapidScenario() {
        runScenario("fullscreen-rapid", FULLSCREEN_RAPID_TIMEOUT_SECONDS)
    }

    @Test
    fun threadTitleScenario() {
        runScenario("thread-title", THREAD_TITLE_TIMEOUT_SECONDS)
    }

    @Test
    fun displayModesScenario() {
        runScenario("display-modes", DISPLAY_MODES_TIMEOUT_SECONDS, "display modes")
    }

    @Test
    fun visibilityPolicyScenario() {
        runScenario("visibility-policy", VISIBILITY_POLICY_TIMEOUT_SECONDS)
    }

    @Test
    fun multiWindowScenario() {
        runScenario("multi-window", MULTI_WINDOW_TIMEOUT_SECONDS)
    }

    @Test
    fun multiWindowFullscreenScenario() {
        runScenario("multi-window-fullscreen", MULTI_WINDOW_FULLSCREEN_TIMEOUT_SECONDS)
    }

    @Test
    fun tabbingPolicyScenario() {
        runScenario("tabbing-policy", TABBING_POLICY_TIMEOUT_SECONDS)
    }

    @Test
    fun surfaceLossScenario() {
        runScenario("surface-loss", SURFACE_LOSS_TIMEOUT_SECONDS)
    }

    private fun runScenario(scenario: String, timeoutSeconds: Long, vararg expectedLabels: String) {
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
            "org.graphiks.kadre.appkit.AppKitNativeScenariosKt",
            scenario,
        )
            .redirectErrorStream(true)
            .start()
        val output = SynchronizedOutput()
        val drain = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine(output::add)
            } catch (error: Exception) {
                output.add("FAIL scenario output drain threw ${error::class.simpleName}: ${error.message}")
            }
        }.apply {
            name = "appkit-$scenario-output"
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

        val text = output.text()
        val failed = !output.hasResultOk() ||
            (reaped && !process.isAlive && process.exitValue() != 0)
        if (failed) {
            println("--- scenario $scenario driver output ---")
            println(text)
        }
        assertTrue(reaped && !process.isAlive, "could not reap the $scenario scenario:\n$text")
        assertTrue(drain.isAlive.not(), "the $scenario output drain did not finish:\n$text")
        assertTrue(finished, "the $scenario scenario exceeded ${timeoutSeconds}s:\n$text")
        assertEquals(0, process.exitValue(), "the $scenario scenario failed:\n$text")
        assertTrue(output.hasResultOk(), "the $scenario scenario never reported RESULT ok:\n$text")
        expectedLabels.forEach { label ->
            assertTrue(
                label in text,
                "the $scenario scenario never reported '$label':\n$text",
            )
        }
    }

    private class SynchronizedOutput {
        private val lines = Collections.synchronizedList(mutableListOf<String>())

        fun add(line: String) {
            lines += line
        }

        fun text(): String = synchronized(lines) {
            lines.joinToString(System.lineSeparator())
        }

        fun hasResultOk(): Boolean = synchronized(lines) {
            lines.any { it.trim() == "RESULT ok" }
        }
    }

    private companion object {
        const val ACTIVATION_TIMEOUT_SECONDS: Long = 15L
        const val ACTIVE_LOOP_REFUSAL_TIMEOUT_SECONDS: Long = 15L
        const val ACTIVE_LOOP_NESTED_TIMEOUT_SECONDS: Long = 15L
        const val ACTIVE_LOOP_SEQUENTIAL_TIMEOUT_SECONDS: Long = 20L
        const val WAKE_TIMEOUT_SECONDS: Long = 15L
        const val PROGRAMMATIC_CREATE_WAIT_TIMEOUT_SECONDS: Long = 11L
        const val PROGRAMMATIC_CREATE_WAITUNTIL_TIMEOUT_SECONDS: Long = 13L
        const val PROGRAMMATIC_WAKE_WAIT_TIMEOUT_SECONDS: Long = 11L
        const val PROGRAMMATIC_WAKE_WAITUNTIL_TIMEOUT_SECONDS: Long = 13L
        const val PROGRAMMATIC_REQUEST_THREAD_TIMEOUT_SECONDS: Long = 15L
        const val WAIT_NO_SPIN_REDRAW_TIMEOUT_SECONDS: Long = 15L
        const val WAITUNTIL_DEADLINE_WAKE_TIMEOUT_SECONDS: Long = 20L
        const val INPUT_TIMEOUT_SECONDS: Long = 40L
        const val FULLSCREEN_TIMEOUT_SECONDS: Long = 45L
        const val INPUT_BURST_TIMEOUT_SECONDS: Long = 20L
        const val PUMP_BURST_TIMEOUT_SECONDS: Long = 45L
        const val FULLSCREEN_RAPID_TIMEOUT_SECONDS: Long = 30L
        const val THREAD_TITLE_TIMEOUT_SECONDS: Long = 20L
        const val DISPLAY_MODES_TIMEOUT_SECONDS: Long = 15L
        const val VISIBILITY_POLICY_TIMEOUT_SECONDS: Long = 20L
        const val MULTI_WINDOW_TIMEOUT_SECONDS: Long = 35L
        const val MULTI_WINDOW_FULLSCREEN_TIMEOUT_SECONDS: Long = 40L
        const val TABBING_POLICY_TIMEOUT_SECONDS: Long = 20L
        const val SURFACE_LOSS_TIMEOUT_SECONDS: Long = 75L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
    }
}
