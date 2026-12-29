@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import org.graphiks.kadre.CursorControl
import org.graphiks.kadre.CursorIcon
import org.graphiks.kadre.PhysicalPosition
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kffi.objc.NSCursor
import org.graphiks.kffi.objc.NSCursorFrameResizeDirections
import org.graphiks.kffi.objc.NSCursorFrameResizePosition
import org.graphiks.kffi.objc.NSOperatingSystemVersion
import org.graphiks.kffi.objc.NSProcessInfo
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.NSCursor_resizeLeftRightCursor
import org.graphiks.kffi.objc.NSCursor_resizeUpDownCursor
import org.graphiks.kffi.objc.addCursorRect_cursor
import org.graphiks.kffi.objc.invalidateCursorRectsForView
import org.graphiks.kffi.objc.managed.retainStrong
import org.graphiks.kffi.posix.DarwinProcess

/** A public AppKit cursor factory and the system version needed to call it. */
internal data class AppKitCursorSpec(
    val selector: String,
    val requiresMacOs15: Boolean = false,
    val create: (modern: Boolean) -> MemorySegment,
)

/**
 * Maps only shapes with a public AppKit equivalent. Private selectors and visually different
 * substitutes are deliberately not used: an unavailable shape is reported to the caller.
 */
internal fun appKitCursorSpec(icon: CursorIcon): AppKitCursorSpec? = when (icon) {
    CursorIcon.DEFAULT -> AppKitCursorSpec("arrowCursor") { _ -> NSCursor.arrowCursor() }
    CursorIcon.CROSSHAIR -> AppKitCursorSpec("crosshairCursor") { _ -> NSCursor.crosshairCursor() }
    CursorIcon.POINTER -> AppKitCursorSpec("pointingHandCursor") { _ -> NSCursor.pointingHandCursor() }
    CursorIcon.TEXT -> AppKitCursorSpec("IBeamCursor") { _ -> NSCursor.IBeamCursor() }
    CursorIcon.NOT_ALLOWED -> AppKitCursorSpec("operationNotAllowedCursor") { _ ->
        NSCursor.operationNotAllowedCursor()
    }

    CursorIcon.RESIZE_VERTICAL -> AppKitCursorSpec("resizeUpDownCursor") { modern ->
        if (modern) NSCursor.rowResizeCursor() else NSCursor_resizeUpDownCursor()
    }

    CursorIcon.RESIZE_HORIZONTAL -> AppKitCursorSpec("resizeLeftRightCursor") { modern ->
        if (modern) NSCursor.columnResizeCursor() else NSCursor_resizeLeftRightCursor()
    }

    CursorIcon.RESIZE_DIAGONAL_NWSE -> AppKitCursorSpec(
        selector = "frameResizeCursorFromPosition:inDirections:",
        requiresMacOs15 = true,
    ) { _ ->
        NSCursor.frameResizeCursorFromPosition_inDirections(
            NSCursorFrameResizePosition.NSCursorFrameResizePositionTopLeft,
            NSCursorFrameResizeDirections.NSCursorFrameResizeDirectionsAll,
        )
    }

    CursorIcon.RESIZE_DIAGONAL_NESW -> AppKitCursorSpec(
        selector = "frameResizeCursorFromPosition:inDirections:",
        requiresMacOs15 = true,
    ) { _ ->
        NSCursor.frameResizeCursorFromPosition_inDirections(
            NSCursorFrameResizePosition.NSCursorFrameResizePositionTopRight,
            NSCursorFrameResizeDirections.NSCursorFrameResizeDirectionsAll,
        )
    }

    CursorIcon.MOVE,
    CursorIcon.WAIT,
    CursorIcon.HELP,
    CursorIcon.NONE,
    -> null
}

/** The part of a content view used by the cursor state machine. */
internal interface AppKitCursorView {
    fun invalidate()
    fun addCursorRect(cursor: MemorySegment)
}

/** AppKit cursor rects are per-view, which keeps icon and visibility state independent per window. */
internal class AppKitNativeCursorView(
    private val window: NSWindow,
    private val view: NSView,
) : AppKitCursorView {
    override fun invalidate() {
        window.invalidateCursorRectsForView(view.ptr)
    }

    override fun addCursorRect(cursor: MemorySegment) {
        view.addCursorRect_cursor(view.bounds(), cursor)
    }
}

/** A cursor resource created only when a window first asks to hide its cursor. */
internal interface AppKitInvisibleCursor : AutoCloseable {
    fun pointer(): MemorySegment
}

/** A factory result retained before its creating autorelease pool drains. */
internal interface AppKitCursorOwner : AutoCloseable {
    fun pointer(): MemorySegment
}

internal class AppKitNativeCursorOwner(pointer: MemorySegment) : AppKitCursorOwner {
    private val owner = NSCursor(pointer).retainStrong()

    override fun pointer(): MemorySegment = owner.value.ptr

    override fun close() {
        owner.close()
    }
}

/**
 * Per-window cursor state installed through `resetCursorRects` on the managed content view.
 *
 * Every factory result is retained before its autorelease pool drains. The current icon and the
 * optional invisible cursor are released by [close] after the native view has been torn down.
 */
internal class AppKitCursor(
    private val cursorFactory: (AppKitCursorSpec, Boolean) -> MemorySegment = { spec, modern ->
        spec.create(modern)
    },
    private val ownerFactory: (MemorySegment) -> AppKitCursorOwner = ::AppKitNativeCursorOwner,
    private val invisibleCursor: AppKitInvisibleCursor = AppKitNativeInvisibleCursor(),
    private val isMainThread: () -> Boolean = { DarwinProcess.isMainThread() },
    private val isMacOs15OrLater: () -> Boolean = ::appKitIsMacOs15OrLater,
) : CursorControl, AutoCloseable {
    private var view: AppKitCursorView? = null
    private var iconOwner: AppKitCursorOwner? = null
    private var currentIcon: CursorIcon = CursorIcon.DEFAULT
    private var visible: Boolean = true
    private var closed: Boolean = false
    private var released: Boolean = false
    private var pendingFocusInvalidationFailure: Throwable? = null

    /** Attaches the managed content view and installs the default icon for subsequent resets. */
    fun attachView(view: AppKitCursorView) {
        check(!closed) { "the cursor is closed" }
        check(iconOwner == null) { "the cursor view is already attached" }
        val default = requireNotNull(appKitCursorSpec(CursorIcon.DEFAULT))
        iconOwner = createPointer(default, isMacOs15OrLater())
        this.view = view
        view.invalidate()
    }

    /** Called only from the managed view's `resetCursorRects` override. */
    fun resetCursorRects() {
        if (closed) return
        val currentView = view ?: return
        val pointer = if (visible) iconOwner?.pointer() else invisibleCursor.pointer()
        if (pointer != null) currentView.addCursorRect(pointer)
    }

    /**
     * Rebuilds the view's cursor rects when its window regains key status. Native focus callbacks
     * cannot report an invalidation failure directly, so it is saved for the next loop turn.
     * The accumulator covers the invalidate downcall itself; failures from a synchronous reentrant
     * `resetCursorRects` upcall are contained/reported by kffi and do not reach this catch.
     */
    internal fun onFocus(focused: Boolean) {
        if (!focused || closed) return
        val currentView = view ?: return
        try {
            currentView.invalidate()
        } catch (error: Throwable) {
            recordFocusInvalidationFailure(error)
        }
    }

    /** Rethrows the accumulated focus invalidation failure exactly once on the loop thread. */
    internal fun rethrowFocusInvalidationFailure() {
        val failure = pendingFocusInvalidationFailure
        pendingFocusInvalidationFailure = null
        failure?.let { throw it }
    }

    private fun recordFocusInvalidationFailure(error: Throwable) {
        val previous = pendingFocusInvalidationFailure
        if (previous == null) {
            pendingFocusInvalidationFailure = error
        } else if (previous !== error) {
            previous.addSuppressed(error)
        }
    }

    override fun setIcon(icon: CursorIcon): RequestResult<Unit> {
        if (closed) return closedWindow()
        if (!isMainThread()) return wrongThread()
        val spec = appKitCursorSpec(icon) ?: return unavailable(icon)
        val modern = isMacOs15OrLater()
        if (spec.requiresMacOs15 && !modern) return unavailable(icon)
        val currentView = view ?: return notAttached()
        if (icon == currentIcon) return RequestResult.Success(Unit)

        return try {
            val newOwner = createPointer(spec, modern)
            val previous = iconOwner
            iconOwner = newOwner
            try {
                currentView.invalidate()
            } catch (error: Throwable) {
                iconOwner = previous
                try {
                    newOwner.close()
                } catch (cleanup: Throwable) {
                    error.addSuppressed(cleanup)
                }
                throw error
            }
            currentIcon = icon
            previous?.close()
            RequestResult.Success(Unit)
        } catch (error: Throwable) {
            platformFailure(error)
        }
    }

    override fun setVisible(visible: Boolean): RequestResult<Unit> {
        if (closed) return closedWindow()
        if (!isMainThread()) return wrongThread()
        val currentView = view ?: return notAttached()
        if (this.visible == visible) return RequestResult.Success(Unit)

        return try {
            if (!visible) {
                check(invisibleCursor.pointer() != MemorySegment.NULL) {
                    "AppKit could not create the invisible cursor"
                }
            }
            val previous = this.visible
            this.visible = visible
            try {
                currentView.invalidate()
            } catch (error: Throwable) {
                this.visible = previous
                throw error
            }
            RequestResult.Success(Unit)
        } catch (error: Throwable) {
            platformFailure(error)
        }
    }

    override fun setPosition(position: PhysicalPosition): RequestResult<Unit> {
        if (closed) return closedWindow()
        return RequestResult.Failure(
            RequestError.Unsupported("cursor positioning is not implemented by this backend yet"),
        )
    }

    /** Rejects new requests before the native window and its managed view are torn down. */
    fun markClosed() {
        closed = true
    }

    /** Releases the owned cursors after the native view has been torn down. */
    override fun close() {
        if (released) return
        released = true
        closed = true
        val owner = iconOwner
        iconOwner = null
        var failure: Throwable? = null
        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        // Drain before resource cleanup so the deferred failure stays primary and cleanup still runs.
        cleanup { rethrowFocusInvalidationFailure() }
        cleanup { owner?.close() }
        cleanup { invisibleCursor.close() }
        failure?.let { throw it }
    }

    private fun createPointer(spec: AppKitCursorSpec, modern: Boolean): AppKitCursorOwner =
        autoreleasePool {
            val pointer = cursorFactory(spec, modern)
            check(pointer != MemorySegment.NULL) { "NSCursor ${spec.selector} returned nil" }
            ownerFactory(pointer)
        }

    private fun closedWindow(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid("the window is closed"))

    private fun wrongThread(): RequestResult.Failure = RequestResult.Failure(
        RequestError.Invalid("AppKit cursor requests must run on the process main thread"),
    )

    private fun notAttached(): RequestResult.Failure = RequestResult.Failure(
        RequestError.Invalid("the cursor view is not attached"),
    )

    private fun unavailable(icon: CursorIcon): RequestResult.Failure = RequestResult.Failure(
        RequestError.Unsupported("AppKit cursor $icon is unavailable on this system"),
    )

    private fun platformFailure(error: Throwable): RequestResult.Failure = RequestResult.Failure(
        RequestError.Platform(0L, error.message ?: "AppKit cursor request failed"),
    )
}

internal fun appKitIsMacOs15OrLater(): Boolean = autoreleasePool {
    NSProcessInfo(NSProcessInfo.processInfo()).isOperatingSystemAtLeastVersion(
        NSOperatingSystemVersion(15L, 0L, 0L),
    )
}
