package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks the pointer scenario because AppKit requires the process first thread. */
class AppKitPointerLockScenarioTest {
    @Test
    fun pointerLockScenario() {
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
            "org.graphiks.kadre.appkit.AppKitPointerLockScenarioKt",
        )
            .redirectErrorStream(true)
            .start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val drain = Thread {
            process.inputStream.bufferedReader().forEachLine(lines::add)
        }.apply {
            name = "appkit-pointer-lock-scenario-output"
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
        assertTrue(reaped && !process.isAlive, "could not reap the pointer scenario:\n$output")
        assertTrue(drain.isAlive.not(), "the pointer scenario output drain did not finish:\n$output")
        assertTrue(finished, "the pointer scenario exceeded ${SCENARIO_TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the pointer scenario failed:\n$output")
        assertTrue("RESULT ok" in output, "the pointer scenario never reported RESULT ok:\n$output")
        listOf(
            "toolkit claims pointer lock",
            "the window exposes pointer lock",
            "close releases pointer lock",
            "a closed window refuses pointer requests",
        ).forEach { label ->
            assertTrue(label in output, "the pointer scenario did not run: $label\n$output")
        }
        val motionOrPermissionChecked =
            "raw motion reaches application with summed deltas" in output ||
                "permission denial is explicit" in output
        assertTrue(motionOrPermissionChecked, "the pointer scenario checked neither motion nor permission:\n$output")
        if ("raw motion reaches application with summed deltas" in output) {
            listOf(
                "post-unlock sentinel reaches the tap",
                "no raw motion arrives after unlock",
                "pointer can be locked again",
                "post-relock marked motion reaches application with fresh sums",
            ).forEach { label ->
                assertTrue(label in output, "the granted pointer path did not run: $label\n$output")
            }
        }
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 30L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
    }
}
