package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks the text input scenario because AppKit requires the process first thread. */
class AppKitTextInputScenarioTest {
    @Test
    fun textInputScenario() {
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
            "org.graphiks.kadre.appkit.AppKitTextInputScenarioKt",
        )
            .redirectErrorStream(true)
            .start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val drain = Thread {
            process.inputStream.bufferedReader().forEachLine(lines::add)
        }.apply {
            name = "appkit-text-input-scenario-output"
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
        assertTrue(reaped && !process.isAlive, "could not reap the text input scenario:\n$output")
        assertTrue(drain.isAlive.not(), "the text input scenario output drain did not finish:\n$output")
        assertTrue(finished, "the text input scenario exceeded ${SCENARIO_TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the text input scenario failed:\n$output")
        assertTrue("RESULT ok" in output, "the text input scenario never reported RESULT ok:\n$output")
        listOf(
            "managed view adopts all 11 NSTextInputClient selectors",
            "direct NSString insertText commits one Text under the focused window",
            "direct NSAttributedString insertText commits one Text",
            "marked text emits no Text and reports coherent ranges",
            "marked then insert commits exactly once and clears marked",
            "range, struct, Boolean and NULL-out-range ABI answers are coherent",
            "returned attributed string and attributes survive the callback pool",
            "posted ASCII produces Key then Text under the correct WindowId",
            "two-window routing keeps posted Text under the focused WindowId",
            "an unfocused window rejects late direct commits while the focused one accepts",
            "focus loss cancels composition without a stale commit",
            "focus regain does not replay the cancelled composition",
            "posted Return produces exactly one newline Text",
            "MANUAL-OPT-IN: real input-source dead keys and IME candidate selection are not validated",
        ).forEach { label ->
            assertTrue(label in output, "the text input scenario did not run: $label\n$output")
        }
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 60L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
    }
}
