package org.graphiks.kadre.wayland

import java.lang.foreign.MemorySegment
import org.graphiks.kffi.wayland.managed.WaylandClient
import org.graphiks.kffi.wayland.managed.WaylandSeat
import org.graphiks.kffi.wayland.virtualPointerButton
import org.graphiks.kffi.wayland.virtualPointerFrame
import org.graphiks.kffi.wayland.virtualPointerMotionAbsolute

/**
 * A measured pointer drag injected through `zwlr_virtual_pointer_v1` on a **separate** connection.
 *
 * The toolkit's own connection cannot be reused: [WaylandToolkit.connect] has already consumed the
 * registry burst, so a globals listener added late would never see the seat. A second client sees
 * the burst on its first roundtrip and can inject compositor input, which the scratch probe proved
 * by moving a floating window exactly (100, 50) with five (20, 10) steps.
 *
 * The motion extents are the headless output's exact 1280x720: absolute motion is scaled by the
 * extents, so a wrong pair (for example the 640x480 of `injectPointerMotion`) lands the pointer
 * somewhere other than the title bar being dragged.
 */
internal class VirtualPointerDrag private constructor(
    private val client: WaylandClient,
    private val seat: WaylandSeat,
    private val pointer: MemorySegment,
) : AutoCloseable {

    /** Press at ([startX], [startY]), move [steps] increments of ([stepX], [stepY]), release. */
    fun drag(startX: Double, startY: Double, stepX: Int = 20, stepY: Int = 10, steps: Int = 5): Unit {
        fun motion(x: Double, y: Double) {
            virtualPointerMotionAbsolute(pointer, 0, x, y, OUTPUT_WIDTH, OUTPUT_HEIGHT)
            virtualPointerFrame(pointer)
            check(client.flush() >= 0)
            check(client.roundtrip())
        }

        motion(startX, startY)
        virtualPointerButton(pointer, 0, BTN_LEFT, 1)
        virtualPointerFrame(pointer)
        check(client.flush() >= 0)
        check(client.roundtrip())
        for (step in 1..steps) {
            motion(startX + stepX * step, startY + stepY * step)
            Thread.sleep(100)
        }
        virtualPointerButton(pointer, 0, BTN_LEFT, 0)
        virtualPointerFrame(pointer)
        check(client.flush() >= 0)
        check(client.roundtrip())
        Thread.sleep(300)
    }

    /** Closes the seat and the client; disconnect reclaims the raw pointer and manager. */
    override fun close() {
        seat.close()
        client.close()
    }

    internal companion object {
        private const val OUTPUT_WIDTH: Double = 1280.0
        private const val OUTPUT_HEIGHT: Double = 720.0
        private const val BTN_LEFT: Int = 0x110

        fun connect(): VirtualPointerDrag {
            val client = requireNotNull(WaylandClient.connect()) {
                "no Wayland compositor: WAYLAND_DISPLAY is unset or the socket refused the connection"
            }
            try {
                // Registered before the first roundtrip: on a fresh connection the registry burst
                // arrives with that roundtrip, and the first wl_seat advertised is the one to bind.
                var seatName: Int? = null
                val globals = client.registry.addGlobalsListener(
                    onGlobal = { name, interfaceName, _ ->
                        if (interfaceName == "wl_seat" && seatName == null) seatName = name
                    },
                )
                check(client.roundtrip()) { "the compositor closed the connection during the initial roundtrip" }
                globals.revoke()
                val seat = requireNotNull(seatName?.let(client::bindSeat)) {
                    "the compositor advertises no wl_seat"
                }
                val manager = requireNotNull(client.bindVirtualPointerManager()) {
                    "the compositor advertises no zwlr_virtual_pointer_manager_v1"
                }
                val pointer = requireNotNull(client.createVirtualPointer(manager, seat)) {
                    "failed to create a virtual pointer on the seat"
                }
                return VirtualPointerDrag(client, seat, pointer)
            } catch (failure: Throwable) {
                client.close()
                throw failure
            }
        }
    }
}
