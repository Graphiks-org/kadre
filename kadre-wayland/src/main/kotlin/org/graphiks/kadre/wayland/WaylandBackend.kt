package org.graphiks.kadre.wayland

import org.graphiks.kadre.Window
import org.graphiks.kffi.wayland.managed.WaylandClient
import org.graphiks.kffi.wayland.managed.WaylandSurface
import org.graphiks.kffi.wayland.managed.WaylandToplevel
import org.graphiks.kffi.wayland.managed.WaylandXdgSurface

/**
 * The kffi objects behind a Wayland window's [org.graphiks.kadre.NativeSurface.Wayland].
 *
 * The portable contract hands out raw addresses because that is all Vulkan, wgpu and Dawn need. A
 * software renderer needs one thing more: `wl_buffer`s must be allocated on the *same* `wl_display`
 * as the surface they are attached to, so a consumer cannot open a second connection and paint
 * blindly. This is that escape hatch.
 *
 * It lives in the Wayland module rather than in the contract on purpose: no other backend can offer
 * it, and adding it to the common API would make every other platform carry a type it cannot fill.
 */
public class WaylandWindowBackend internal constructor(
    public val client: WaylandClient,
    public val surface: WaylandSurface,
    public val xdgSurface: WaylandXdgSurface,
    public val toplevel: WaylandToplevel,
)

/**
 * The Wayland objects behind [this] window, or `null` when it is not a Wayland window.
 *
 * Call this once and keep the result for as long as the surface lives; it is re-created when the
 * surface is, exactly like [org.graphiks.kadre.SurfaceHost.current].
 */
public fun Window.waylandBackend(): WaylandWindowBackend? = (this as? WaylandWindow)?.backend
