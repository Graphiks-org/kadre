package org.graphiks.kadre.wayland

import java.io.File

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
        val tree = ProcessBuilder("swaymsg", "-s", socket.absolutePath, "-t", "get_tree").start()
        val json = tree.inputStream.bufferedReader().use { it.readText() }
        val treeErrors = tree.errorStream.bufferedReader().use { it.readText() }
        check(tree.waitFor() == 0) { "swaymsg -t get_tree failed: $treeErrors" }

        // -r: @tsv must emit real tabs, not a JSON-quoted string, for the field split below.
        val jq = ProcessBuilder("jq", "--arg", "appid", appId, "-r", FILTER).start()
        jq.outputStream.bufferedWriter().use { it.write(json) }
        val rows = jq.inputStream.bufferedReader().use { it.readText() }
        val jqErrors = jq.errorStream.bufferedReader().use { it.readText() }
        check(jq.waitFor() == 0) { "jq failed: $jqErrors" }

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

    /** `SWAYSOCK` when set, otherwise the newest `sway-ipc*.sock` under `XDG_RUNTIME_DIR`. */
    private fun socket(): File {
        System.getenv("SWAYSOCK")?.let { return File(it) }
        val runtimeDir = System.getenv("XDG_RUNTIME_DIR")
            ?: error("neither SWAYSOCK nor XDG_RUNTIME_DIR is set")
        return File(runtimeDir)
            .listFiles { file -> file.name.startsWith("sway-ipc") && file.name.endsWith(".sock") }
            .orEmpty()
            .maxByOrNull { it.lastModified() }
            ?: error("no sway-ipc*.sock under $runtimeDir")
    }
}
