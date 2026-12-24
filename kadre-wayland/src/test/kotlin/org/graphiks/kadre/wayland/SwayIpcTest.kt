package org.graphiks.kadre.wayland

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Behavioral tests for [SwayIpc] socket selection and child-process reads. The stale-socket,
 * zero-live, ambiguous-live and pipe-deadlock tests pin the selection and draining contract: a
 * live older socket wins over a stale newer one, zero or multiple live candidates are rejected,
 * and a child that writes large stderr before stdout cannot deadlock the parent. The
 * explicit-priority and blank-fallback tests pin behavior that is already correct and must keep
 * passing.
 */
class SwayIpcTest {

    @Test
    fun newerStaleSocketDoesNotWin() = withTempDir("swayipc-stale") { dir ->
        val live = File(dir, "sway-ipc.0.101.sock").apply { writeText("live") }
        val stale = File(dir, "sway-ipc.0.202.sock").apply { writeText("stale") }
        val now = System.currentTimeMillis()
        assertTrue(live.setLastModified(now - 60_000), "could not age the live socket")
        assertTrue(stale.setLastModified(now), "could not refresh the stale socket")
        assertNotEquals(live.lastModified(), stale.lastModified())
        assertTrue(stale.lastModified() > live.lastModified(), "the stale socket must be newer")

        val selected = SwayIpc.selectSocket(dir, null) { pid -> pid == 101L }

        assertEquals(
            live.absolutePath,
            selected.absolutePath,
            "the live older socket must win over the stale newer one",
        )
    }

    @Test
    fun zeroLiveSocketIsRejected() = withTempDir("swayipc-zero") { dir ->
        val thrown = assertFailsWith<IllegalStateException> {
            SwayIpc.selectSocket(dir, null) { _ -> true }
        }
        assertTrue(
            thrown.message?.contains("exactly one live sway") == true,
            "zero live sockets must be rejected with 'exactly one live sway', got: ${thrown.message}",
        )
    }

    @Test
    fun ambiguousLiveSocketsAreRejected() = withTempDir("swayipc-ambiguous") { dir ->
        File(dir, "sway-ipc.0.101.sock").writeText("one")
        File(dir, "sway-ipc.0.202.sock").writeText("two")

        val thrown = assertFailsWith<IllegalStateException> {
            SwayIpc.selectSocket(dir, null) { _ -> true }
        }
        assertTrue(
            thrown.message?.contains("exactly one live sway") == true,
            "ambiguous live sockets must be rejected with 'exactly one live sway', got: ${thrown.message}",
        )
    }

    @Test
    fun explicitSwaySockHasPriority() = withTempDir("swayipc-explicit") { dir ->
        val explicit = File(dir, "explicit.sock").apply { writeText("explicit") }
        val missingRuntimeDir = File(dir, "no-such-runtime-dir")

        val selected = SwayIpc.selectSocket(missingRuntimeDir, explicit.absolutePath) { _ ->
            error("liveness must not be consulted")
        }

        assertEquals(explicit.absolutePath, selected.absolutePath)
    }

    @Test
    fun blankSwaySockFallsBack() = withTempDir("swayipc-blank") { dir ->
        val candidate = File(dir, "sway-ipc.0.101.sock").apply { writeText("candidate") }

        val selected = SwayIpc.selectSocket(dir, " ") { _ -> true }

        assertEquals(candidate.absolutePath, selected.absolutePath)
    }

    @Test
    fun largeStdoutAndStderrDoNotDeadlock() {
        val dir = Files.createTempDirectory("swayipc-pipes").toFile()
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "swayipc-pipe-reader").apply { isDaemon = true }
        }
        var process: Process? = null
        try {
            val source = File(dir, "PipeChild.java").apply { writeText(PIPE_CHILD) }
            val executable = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
            val javaBin = File(System.getProperty("java.home"), "bin/$executable")
            val child = ProcessBuilder(javaBin.absolutePath, source.absolutePath).start()
            process = child

            val future = executor.submit(Callable { SwayIpc.runProcess(child) })
            val output = try {
                future.get(10, TimeUnit.SECONDS)
            } catch (timeout: TimeoutException) {
                child.destroyForcibly()
                child.waitFor(5, TimeUnit.SECONDS)
                closeQuietly(child.outputStream)
                closeQuietly(child.inputStream)
                closeQuietly(child.errorStream)
                future.cancel(true)
                executor.shutdownNow()
                throw AssertionError(
                    "SwayIpc.runProcess deadlocked: the child wrote 1 MiB of stderr before 1 MiB of " +
                        "stdout while the parent read stdout to EOF before draining stderr",
                    timeout,
                )
            }
            assertEquals(0, output.exitCode)
            assertEquals("O".repeat(1024 * 1024), output.stdout)
            assertEquals("E".repeat(1024 * 1024), output.stderr)
        } finally {
            val child = process
            if (child != null) {
                if (child.isAlive) child.destroyForcibly()
                child.waitFor(5, TimeUnit.SECONDS)
                closeQuietly(child.outputStream)
                closeQuietly(child.inputStream)
                closeQuietly(child.errorStream)
                assertFalse(child.isAlive, "the child JVM must be reaped")
                assertFalse(child.toHandle().isAlive, "the child JVM handle must not stay alive")
                assertTrue(child.children().toList().isEmpty(), "no shell grandchildren may leak")
            }
            executor.shutdownNow()
            dir.deleteRecursively()
        }
    }

    private fun withTempDir(prefix: String, block: (File) -> Unit) {
        val dir = Files.createTempDirectory(prefix).toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** A forcibly destroyed child can already have closed its streams, so closing is best-effort. */
    private fun closeQuietly(stream: java.io.Closeable) {
        try {
            stream.close()
        } catch (_: Exception) {
        }
    }
}

/** Writes 1 MiB of stderr before 1 MiB of stdout, so a parent that reads stdout first deadlocks. */
private val PIPE_CHILD = """
    public class PipeChild {
        public static void main(String[] args) {
            System.err.print("E".repeat(1024 * 1024));
            System.err.flush();
            System.out.print("O".repeat(1024 * 1024));
            System.out.flush();
        }
    }
""".trimIndent()
