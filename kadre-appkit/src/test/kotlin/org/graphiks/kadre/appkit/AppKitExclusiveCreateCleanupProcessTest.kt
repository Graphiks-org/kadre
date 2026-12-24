package org.graphiks.kadre.appkit

import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Forks the creation-cleanup driver because the creation under test builds a real `NSWindow`,
 * which AppKit gates on the process first thread that a Gradle test worker does not have.
 *
 * Every exclusive lease is faked inside the driver, so no real display is captured or
 * reconfigured: this runs in the default test task on any macOS, with no opt-in variable.
 */
class AppKitExclusiveCreateCleanupProcessTest {
    @Test
    fun exclusiveCreationFailureClosesTheWindowAndAggregatesCleanup() {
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
            "org.graphiks.kadre.appkit.AppKitExclusiveCreateCleanupDriverKt",
        )
            .redirectErrorStream(true)
            .start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val drain = Thread {
            process.inputStream.bufferedReader().forEachLine(lines::add)
        }.apply {
            name = "appkit-exclusive-create-cleanup-output"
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
        assertTrue(reaped && !process.isAlive, "could not reap the creation-cleanup driver:\n$output")
        assertTrue(drain.isAlive.not(), "the creation-cleanup output drain did not finish:\n$output")
        assertTrue(finished, "the creation-cleanup driver exceeded ${SCENARIO_TIMEOUT_SECONDS}s:\n$output")
        assertEquals(0, process.exitValue(), "the creation-cleanup driver failed:\n$output")
        assertTrue("RESULT ok" in output, "the creation-cleanup driver never reported RESULT ok:\n$output")
        listOf(
            "A create never returns Success when exclusive entry fails after mutation",
            "A the Platform message aggregates entry and close exactly",
            "A the unconfirmed lease was transferred to the registry exactly once",
            "A the created native window posted exactly one close notification",
            "B a clean close returns the entry failure unchanged",
            "C a plain window still creates after the failed exclusive creations",
        ).forEach { label ->
            assertTrue(label in output, "the creation-cleanup driver did not run: $label\n$output")
        }
    }

    private companion object {
        const val SCENARIO_TIMEOUT_SECONDS: Long = 120L
        const val CLEANUP_TIMEOUT_SECONDS: Long = 5L
    }
}
