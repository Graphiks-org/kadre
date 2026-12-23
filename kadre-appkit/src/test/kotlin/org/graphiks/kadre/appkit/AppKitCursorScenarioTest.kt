package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks the cursor scenario because AppKit requires the process first thread. */
class AppKitCursorScenarioTest {
    @Test
    fun cursorScenario() {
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
            "org.graphiks.kadre.appkit.AppKitCursorScenarioKt",
        )
            .redirectErrorStream(true)
            .start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val drain = Thread {
            process.inputStream.bufferedReader().forEachLine(lines::add)
        }.apply {
            name = "appkit-cursor-scenario-output"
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
        assertTrue(drain.isAlive.not(), "the cursor scenario output drain did not finish:\n$output")
        assertTrue(finished, "the cursor scenario exceeded ${SCENARIO_TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the cursor scenario failed:\n$output")
        assertTrue("RESULT ok" in output, "the cursor scenario never reported RESULT ok:\n$output")
        listOf(
            "AppKit applies the requested icon",
            "hiding replaces the visible icon",
            "an icon change while hidden succeeds",
            "hiding survives an icon change",
            "showing restores the requested icon",
            "cursor positioning remains explicitly Unsupported",
            "a closed window refuses cursor requests",
        ).forEach { label ->
            assertTrue(label in output, "the cursor scenario did not run: $label\n$output")
        }
        val diagonalChecked =
            ("AppKit applies the NWSE diagonal resize icon" in output &&
                "AppKit applies the NESW diagonal resize icon" in output) ||
                "diagonal resize icons are refused before macOS 15" in output
        assertTrue(diagonalChecked, "the cursor scenario did not check diagonal resize icons:\n$output")
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 30L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
    }
}
