package org.graphiks.kadre.wayland.demo

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.wayland.WaylandToolkit
import org.graphiks.kadre.wayland.WaylandWindowBackend
import org.graphiks.kadre.wayland.waylandBackend
import org.graphiks.kffi.wayland.managed.WaylandShmBuffer

/**
 * The smallest consumer that proves the contract against a real compositor.
 *
 * It paints itself with `wl_shm` rather than through a GPU, which is the point: the toolkit hands out
 * a native surface and knows nothing about what draws into it. When a Vulkan or wgpu backend is
 * wired in later, only [allocate] and [paint] change.
 */
public fun main(): Unit {
    when (val connected = WaylandToolkit.connect()) {
        is RequestResult.Failure -> {
            System.err.println("kadre: ${connected.error.message}")
        }

        is RequestResult.Success -> connected.value.use { toolkit ->
            toolkit.createEventLoop().runBlocking(SpikeApplication())
        }
    }
}

private class SpikeApplication : Application {

    private var window: Window? = null
    private var backend: WaylandWindowBackend? = null
    private var applicationHost: ApplicationHost? = null
    private var frames: Long = 0
    private var motionPrints: Int = 0
    private var size: PhysicalSize? = null

    /**
     * Two buffers, not one.
     *
     * A single `wl_buffer` cannot drive an animation: the compositor keeps owning it while it is on
     * screen, so waiting for its release before drawing the next frame deadlocks against a
     * compositor waiting for the next frame before releasing. Alternating two buffers is the
     * minimum a swapchain has to be, and the demo exercises that shape on purpose.
     */
    private val buffers: Array<WaylandShmBuffer?> = arrayOfNulls(BUFFER_COUNT)
    private val available: BooleanArray = BooleanArray(BUFFER_COUNT) { true }
    private var next: Int = 0

    /**
     * Where the stripe currently sits, per buffer.
     *
     * The two buffers hold different frames, so they hold different stripe positions. One shared
     * position erases the wrong column in half the frames, and the animation turns into a comb of
     * leftover stripes.
     */
    private val stripeX: IntArray = IntArray(BUFFER_COUNT) { -1 }

    override fun onStart(host: ApplicationHost) {
        applicationHost = host
        val created = host.createWindow(
            WindowAttributes(
                title = "kadre — Wayland spike",
                appId = "org.graphiks.kadre.demo",
                size = LogicalSize(800.0, 480.0),
                visible = true,
                decorations = true,
            ),
        )
        when (created) {
            is RequestResult.Failure -> {
                System.err.println("kadre: cannot create a window: ${created.error.message}")
                host.exit()
            }

            is RequestResult.Success -> {
                window = created.value
                backend = created.value.waylandBackend()
                println("kadre: toplevel created, waiting for the first configure")
            }
        }
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        when (event) {
            is WindowEvent.Surface -> onSurfaceEvent(event.event)
            WindowEvent.CloseRequested -> {
                println("kadre: close requested")
                val closing = this.window
                this.window = null
                backend = null
                size = null
                retireBuffers()
                closing?.close()
                applicationHost?.exit()
            }

            is WindowEvent.Focused -> println("kadre: focus ${if (event.focused) "in" else "out"}")
            is WindowEvent.Key -> println("kadre: key ${describe(event)}")
            is WindowEvent.PointerEntered -> println("kadre: pointer entered=${event.entered}")
            is WindowEvent.PointerButton ->
                println("kadre: ${event.button} ${event.state} at ${event.position}")
            is WindowEvent.Scroll -> println("kadre: scroll ${event.delta} at ${event.position}")

            // A moving cursor produces one of these per frame; the first few are enough to see that
            // positions are in physical pixels and relative to the surface.
            is WindowEvent.PointerMoved ->
                if (motionPrints++ < MOTION_PRINT_BUDGET) println("kadre: pointer at ${event.position}")

            is WindowEvent.Resized, is WindowEvent.ScaleFactorChanged,
            WindowEvent.RedrawRequested, is WindowEvent.Text, is WindowEvent.Touch,
            -> Unit
        }
    }

    /**
     * Physical identity, modifiers and the repeat flag on one line.
     *
     * `logical` is not printed because it is always absent here: this backend has no `xkbcommon`, so
     * the character a key types is unknown to it, and the demo must not pretend otherwise.
     */
    private fun describe(event: WindowEvent.Key): String {
        val held = buildList {
            if (event.modifiers.shift) add("shift")
            if (event.modifiers.control) add("ctrl")
            if (event.modifiers.alt) add("alt")
            if (event.modifiers.meta) add("meta")
            if (event.modifiers.capsLock) add("caps")
            if (event.modifiers.numLock) add("num")
        }
        val repeat = if (event.repeat) " repeat" else ""
        val suffix = if (held.isEmpty()) "" else " +${held.joinToString("+")}"
        return "${event.physical} ${event.state}$repeat$suffix"
    }

    override fun onAboutToWait(host: ApplicationHost) {
        paint()
        host.controlFlow = ControlFlow.WaitUntil(host.now() + FRAME_BUDGET)
    }

    override fun onExit(host: ApplicationHost) {
        println("kadre: loop exited after $frames frames")
    }

    private fun onSurfaceEvent(event: SurfaceEvent) {
        when (event) {
            is SurfaceEvent.Created -> {
                println("kadre: surface created ${event.sizePx} at scale ${event.scale.value}")
                allocate(event.sizePx)
            }

            is SurfaceEvent.Resized -> {
                println("kadre: surface resized to ${event.sizePx}")
                allocate(event.sizePx)
            }

            SurfaceEvent.Lost -> {
                println("kadre: surface lost")
                retireBuffers()
                size = null
            }
        }
    }

    private fun allocate(size: PhysicalSize) {
        val backend = backend ?: return
        // Generation ordering is explicit: the old generation is retired before the new one is
        // installed below. At retire(), kffi revokes the old generation's not-yet-engaged release
        // callbacks; an already-engaged callback may still complete concurrently in general
        // (kffi's documented quiescence limit). This demo's event loop is single-threaded, so
        // release dispatch and allocate() are serialized and a late release cannot mutate the new
        // generation's `available` array here; no kadre-native release queue or attach-state
        // tracking is added.
        retireBuffers()
        for (index in 0 until BUFFER_COUNT) {
            val buffer = backend.client.createShmBuffer(size.width, size.height)
            val slot = index
            buffer.addReleaseListener(onRelease = { available[slot] = true })
            fillBackground(buffer.content(), size)
            buffers[slot] = buffer
            available[slot] = true
        }
        this.size = size
        next = 0
        stripeX.fill(-1)
        println("kadre: allocated $BUFFER_COUNT shm buffers of ${size.width}×${size.height}")
    }

    /** Retires the current buffer generation, then clears the array and resets `available`. */
    private fun retireBuffers() {
        buffers.forEach { buffer -> buffer?.retire() }
        buffers.fill(null)
        available.fill(true)
    }

    private fun paint() {
        val size = size ?: return
        val backend = backend ?: return
        frames++

        if (!available[next]) {
            next = (next + 1) % BUFFER_COUNT
            // Every buffer is still on screen: skipping the frame is the honest answer, and it is
            // what a real renderer does when the swapchain is exhausted.
            if (!available[next]) return
        }
        val slot = next
        val buffer = buffers[slot] ?: return

        val pixels = buffer.content()
        val stripeWidth = minOf(64, size.width)
        val travelled = ((frames * 7) % (size.width + stripeWidth).toLong()).toInt()
        val nextStripeX = travelled - stripeWidth

        val previousStripeX = stripeX[slot]
        if (previousStripeX >= 0) {
            paintColumns(pixels, size, previousStripeX, stripeWidth, restoreBackground = true)
        }
        paintColumns(pixels, size, nextStripeX, stripeWidth, restoreBackground = false)
        stripeX[slot] = nextStripeX

        available[slot] = false
        backend.surface.attachAndCommit(buffer)
        next = (slot + 1) % BUFFER_COUNT

        if (frames % 60L == 0L) {
            println("kadre: frame $frames, drawable ${size.width}×${size.height}")
        }
    }

    private fun fillBackground(pixels: MemorySegment, size: PhysicalSize) {
        for (y in 0 until size.height) {
            val argb = backgroundAt(y, size.height)
            for (x in 0 until size.width) {
                pixels.set(ValueLayout.JAVA_INT, ((y.toLong() * size.width) + x) * 4, argb)
            }
        }
    }

    private fun paintColumns(
        pixels: MemorySegment,
        size: PhysicalSize,
        startX: Int,
        stripeWidth: Int,
        restoreBackground: Boolean,
    ) {
        val endX = startX + stripeWidth
        for (column in startX until endX) {
            if (column < 0 || column >= size.width) continue
            for (y in 0 until size.height) {
                val argb = if (restoreBackground) backgroundAt(y, size.height) else STRIPE_COLOR
                pixels.set(ValueLayout.JAVA_INT, ((y.toLong() * size.width) + column) * 4, argb)
            }
        }
    }

    /** Vertical gradient, ARGB8888: the row index is the whole state, so erasing is exact. */
    private fun backgroundAt(y: Int, height: Int): Int {
        val shade = 24 + (56 * y / height)
        return (0xFF shl 24) or (shade shl 16) or (shade shl 8) or (0x40 + shade / 2)
    }

    private companion object {
        const val BUFFER_COUNT: Int = 2
        const val MOTION_PRINT_BUDGET: Int = 6
        val FRAME_BUDGET = 16.milliseconds
        const val STRIPE_COLOR: Int = (0xFF shl 24) or (0xF0 shl 16) or (0x8C shl 8) or 0x28
    }
}
