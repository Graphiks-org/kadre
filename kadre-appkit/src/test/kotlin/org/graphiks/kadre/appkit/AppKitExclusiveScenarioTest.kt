package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Forks the opt-in scenario because exclusive AppKit presentation requires the process first thread. */
class AppKitExclusiveScenarioTest {
    @Test
    fun exclusiveFullscreenScenario() {
        assumeTrue(
            System.getProperty("os.name")?.startsWith("Mac OS") == true,
            "the AppKit backend is macOS-only",
        )
        assumeTrue(System.getenv("KADRE_APPKIT_EXCLUSIVE_SCENARIO") == "1")
        assumeTrue(
            System.getProperty("os.version")?.substringBefore('.')?.toIntOrNull()?.let { it >= 26 } == true,
            "exclusive fullscreen requires macOS 26 or later",
        )

        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java,
            "-XstartOnFirstThread",
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            System.getProperty("java.class.path"),
            "org.graphiks.kadre.appkit.AppKitExclusiveScenarioKt",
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
            name = "appkit-exclusive-scenario-output"
            isDaemon = true
            start()
        }

        // The child has its own run and cleanup deadlines. Never destroy it forcibly after the
        // outer grace: it may still own the primary display and must be allowed to restore it.
        val finished = process.waitFor(OUTER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (finished) {
            drain.join(TimeUnit.SECONDS.toMillis(OUTER_GRACE_SECONDS))
        }
        val output = synchronized(lines) { lines.joinToString(System.lineSeparator()) }

        assertTrue(
            finished,
            "the exclusive scenario exceeded ${OUTER_TIMEOUT_SECONDS}s and was left running " +
                "so restoration could finish:\n$output",
        )
        assertTrue(!drain.isAlive, "the exclusive scenario output drain did not finish:\n$output")
        assertEquals(0, process.exitValue(), "the exclusive scenario failed:\n$output")
        assertTrue(
            output.lineSequence().any { it.trim() == "RESULT ok" },
            "the exclusive scenario never reported RESULT ok:\n$output",
        )
        listOf(
            "initial primary mode retained",
            "alternate native mode required",
            "visible fixed-size window created",
            "certified exclusive entry",
            "layer address unchanged during exclusive entry",
            "geometry events match exclusive entry readback",
            "setFullscreen(null) restores display mode",
            "setFullscreen(null) restores style frame and level",
            "geometry events match restoration readback",
            "creation-time exclusive entry certified",
            "close-driven display restoration",
            "finally closes owned windows",
            "final initial mode identity and CFEqual restoration",
            "all copied display-mode references released",
        ).forEach { label ->
            assertTrue(label in output, "the exclusive scenario did not run: $label\n$output")
        }
    }

    private companion object {
        const val OUTER_GRACE_SECONDS: Long = 10L
        const val OUTER_TIMEOUT_SECONDS: Long =
            APPKIT_EXCLUSIVE_RUN_DEADLINE_SECONDS +
                APPKIT_EXCLUSIVE_CLEANUP_DEADLINE_SECONDS +
                OUTER_GRACE_SECONDS
    }
}
