package org.graphiks.kadre.wayland

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/** One rectangle from sway's IPC tree, in the coordinate space sway reports for it. */
internal data class SwayRect(val x: Int, val y: Int, val width: Int, val height: Int)

/** The sway node of one mapped window, read through `swaymsg -t get_tree`. */
internal data class SwayWindow(
    val type: String,
    val border: String,
    val rect: SwayRect,
    val decoRect: SwayRect,
    val geometry: SwayRect,
)

internal data class ProcessOutput(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
)

/**
 * Reads the sway IPC tree through `swaymsg` and `jq` instead of parsing the JSON by hand:
 * `app_id` appears after the rectangles in sway's objects, so a regex over the raw tree cannot
 * reliably associate a node with its own rectangles.
 */
internal object SwayIpc {

    private val FILTER = """
        .. | objects | select(.app_id? == ${'$'}appid) |
        [
          .type, .border,
          .rect.x, .rect.y, .rect.width, .rect.height,
          .deco_rect.x, .deco_rect.y, .deco_rect.width, .deco_rect.height,
          .geometry.x, .geometry.y, .geometry.width, .geometry.height
        ] | @tsv
    """.trimIndent()

    private const val FIELD_COUNT = 14

    /** The node mapped with [appId], or `null` when no node carries that app id yet. */
    fun window(appId: String): SwayWindow? {
        val socket = socket()
        val tree = runProcess(
            ProcessBuilder("swaymsg", "-s", socket.absolutePath, "-t", "get_tree").start(),
        )
        check(tree.exitCode == 0) { "swaymsg -t get_tree failed: ${tree.stderr}" }
        val json = tree.stdout

        // -r: @tsv must emit real tabs, not a JSON-quoted string, for the field split below.
        val jq = runProcess(
            ProcessBuilder("jq", "--arg", "appid", appId, "-r", FILTER).start(),
            json,
        )
        check(jq.exitCode == 0) { "jq failed: ${jq.stderr}" }
        val rows = jq.stdout

        val row = rows.lineSequence().firstOrNull { it.isNotBlank() } ?: return null
        val fields = row.split('\t')
        check(fields.size == FIELD_COUNT) { "expected $FIELD_COUNT TSV fields, got ${fields.size}: $row" }
        fun int(index: Int): Int = fields[index].toIntOrNull()
            ?: error("TSV field $index is not an integer: ${fields[index]}")
        return SwayWindow(
            type = fields[0],
            border = fields[1],
            rect = SwayRect(int(2), int(3), int(4), int(5)),
            decoRect = SwayRect(int(6), int(7), int(8), int(9)),
            geometry = SwayRect(int(10), int(11), int(12), int(13)),
        )
    }

    internal fun command(command: String) {
        val socket = socket()
        val result = runProcess(
            ProcessBuilder("swaymsg", "-s", socket.absolutePath, "-t", "command", command).start(),
        )
        check(result.exitCode == 0) { "swaymsg command failed: ${result.stderr}" }
    }

    internal fun runProcess(process: Process, input: String? = null): ProcessOutput {
        val executor = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable).apply { isDaemon = true }
        }
        try {
            val stdout = CompletableFuture.supplyAsync(
                { process.inputStream.bufferedReader().use { it.readText() } },
                executor,
            )
            val stderr = CompletableFuture.supplyAsync(
                { process.errorStream.bufferedReader().use { it.readText() } },
                executor,
            )
            if (input != null) {
                process.outputStream.bufferedWriter().use { it.write(input) }
            }
            CompletableFuture.allOf(stdout, stderr).get()
            val exitCode = process.waitFor()
            return ProcessOutput(stdout.get(), stderr.get(), exitCode)
        } catch (throwable: Throwable) {
            process.destroyForcibly()
            throw throwable
        } finally {
            executor.shutdownNow()
        }
    }

    private val SOCKET_NAME = Regex("sway-ipc\\.(\\d+)\\.(\\d+)\\.sock")

    internal fun selectSocket(
        runtimeDir: File,
        swaySock: String?,
        isLiveSway: (Long) -> Boolean,
    ): File {
        if (!swaySock.isNullOrBlank()) return File(swaySock)
        val candidates = runtimeDir.listFiles().orEmpty().mapNotNull { file ->
            val match = SOCKET_NAME.matchEntire(file.name) ?: return@mapNotNull null
            val pid = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
            if (isLiveSway(pid)) file else null
        }
        check(candidates.size == 1) {
            "expected exactly one live sway IPC socket under $runtimeDir, found ${candidates.size}: $candidates"
        }
        return candidates.single()
    }

    private fun isLiveSwayProcess(pid: Long): Boolean {
        val handle = ProcessHandle.of(pid).orElse(null) ?: return false
        if (!handle.isAlive) return false
        val command = handle.info().command().orElse("")
        return File(command).name == "sway"
    }

    /** `SWAYSOCK` when set, otherwise the single live `sway-ipc.<uid>.<pid>.sock` under `XDG_RUNTIME_DIR`. */
    private fun socket(): File {
        val swaySock = System.getenv("SWAYSOCK")
        if (!swaySock.isNullOrBlank()) return File(swaySock)
        val runtimeDir = System.getenv("XDG_RUNTIME_DIR")
            ?: error("neither SWAYSOCK nor XDG_RUNTIME_DIR is set")
        return selectSocket(File(runtimeDir), swaySock, ::isLiveSwayProcess)
    }
}
