@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import kotlin.math.roundToInt
import org.graphiks.kffi.objc.CAMetalLayer
import org.graphiks.kffi.objc.CGPoint
import org.graphiks.kffi.objc.CGRect
import org.graphiks.kffi.objc.CGSize
import org.graphiks.kffi.objc.NSBackingStoreType
import org.graphiks.kffi.objc.NSPoint
import org.graphiks.kffi.objc.NSSize
import org.graphiks.kffi.objc.NSView
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.NSWindowCollectionBehavior
import org.graphiks.kffi.objc.NSWindowStyleMask
import org.graphiks.kffi.objc.NSWindowTabbingMode
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.kCGFloatingWindowLevel
import org.graphiks.kffi.objc.kCGNormalWindowLevel
import org.graphiks.kffi.objc.managed.ObjCPointerTracking
import org.graphiks.kffi.objc.managed.allocate
import org.graphiks.kffi.objc.managed.installPointerTracking
import org.graphiks.kffi.objc.managed.release
import org.graphiks.kffi.posix.DarwinProcess
import org.graphiks.kadre.CursorControl
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.Insets
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeAddress
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.PointerLock
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.ScaleFactor
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.SurfaceHost
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowChrome
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.WindowLevel

/** An owned `NSWindow` and the `CAMetalLayer` its content view hosts. */
internal class AppKitWindow(
    override val id: WindowId,
    private val native: NSWindow,
    private val contentView: NSView,
    private val layer: MemorySegment,
    private val input: AppKitWindowInput,
    private val inputView: AppKitInputView,
    private val cursorControl: AppKitCursor,
    private val pointerLockControl: AppKitWindowPointerLock,
    private val windowDelegate: AppKitWindowDelegate,
    private val pointerTracking: ObjCPointerTracking,
    private val surfaceHost: AppKitSurfaceHost,
    override val chrome: AppKitChrome,
    private val isMainThread: () -> Boolean,
    private val onWakeUp: () -> Unit,
) : Window {
    override val surface: SurfaceHost get() = surfaceHost

    override val pointerLock: PointerLock? = pointerLockControl
    override val cursor: CursorControl? = cursorControl

    private var redrawRequested: Boolean = false

    var isClosed: Boolean = false
        private set

    /**
     * Delivers the surface loss for this window. The host arms it only after the window's
     * Created event is queued, so a creation that fails earlier keeps this no-op and emits no
     * orphan loss. [close] copies it to a local and resets it to a no-op before invoking it,
     * so a closed window never retains the host through this callback and a repeated close
     * cannot emit a second loss.
     */
    internal var onSurfaceLost: () -> Unit = {}

    fun createdEvent(): WindowEvent = WindowEvent.Surface(
        SurfaceEvent.Created(
            surface = requireNotNull(surfaceHost.current) { "a created window always has a layer" },
            sizePx = surfaceHost.sizePx,
            scale = surfaceHost.scale,
        ),
    )

    /**
     * Reads the native geometry and returns the events it implies.
     *
     * AppKit has no resize callback without a delegate subclass, so the window is sampled on every
     * turn of the loop. That is also the correct model for a game: the drawable size is whatever the
     * content view says it is at frame start, not what a notification claimed earlier.
     */
    fun pollEvents(): List<WindowEvent> {
        if (isClosed) return emptyList()
        // Focus invalidation failures are reported here, never through windowDidBecomeKey:.
        cursorControl.rethrowFocusInvalidationFailure()
        val inputEvents = input.drain()

        // The mask is the only place a transition driven by the system UI shows up, and it is read on
        // every turn anyway: reconciling here is what keeps a later request truthful.
        chrome.observeFullscreen(native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen))

        val bounds = contentView.bounds()
        // A window that is between screens reports 0 while AppKit reconfigures it; the contract
        // requires a strictly positive factor, and 1 is the honest reading of "unknown".
        val scale = ScaleFactor(native.backingScaleFactor().coerceAtLeast(1.0))
        val sizePx = PhysicalSize(
            (bounds.size.width * scale.value).roundToInt(),
            (bounds.size.height * scale.value).roundToInt(),
        )
        val geometryEvents = windowGeometryEvents(surfaceHost.sizePx, surfaceHost.scale, sizePx, scale)
        if (geometryEvents.isNotEmpty()) {
            if (scale != surfaceHost.scale) CAMetalLayer(layer).setContentsScale(scale.value)
            // A consumer may have written drawableSize itself; every geometry change restores the
            // size that SurfaceHost reports to the swapchain owner.
            AppKitLayers.syncDrawableSize(layer, sizePx)
            surfaceHost.update(sizePx, scale)
        }
        return inputEvents + geometryEvents
    }

    override fun requestRedraw() {
        if (isClosed) return
        check(isMainThread()) { WINDOW_REQUEST_WRONG_THREAD }
        redrawRequested = true
        onWakeUp()
    }

    override fun requestClose() {
        if (isClosed) return
        check(isMainThread()) { WINDOW_REQUEST_WRONG_THREAD }
        input.requestClose()
        onWakeUp()
    }

    fun consumeRedrawRequest(): Boolean {
        val pending = redrawRequested
        redrawRequested = false
        return pending
    }

    override fun close() {
        if (isClosed) return
        check(DarwinProcess.isMainThread()) { "AppKit windows must be closed on the main thread" }
        isClosed = true
        redrawRequested = false
        input.close()
        chrome.markClosed()
        cursorControl.markClosed()
        surfaceHost.invalidate()
        autoreleasePool {
            var failure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    val previous = failure
                    if (previous == null) failure = error else previous.addSuppressed(error)
                }
            }

            // First cleanup action: enqueue the surface loss before any native teardown. The
            // callback is copied and reset to a no-op before it runs, so the loss stays unique
            // and a closed window does not retain the host; an enqueue or wake failure is
            // suppressed into the close failure instead of skipping the teardown below.
            cleanup {
                val notifyLoss = onSurfaceLost
                onSurfaceLost = {}
                notifyLoss()
            }

            // Release process-wide pointer ownership before exclusive restoration and native teardown.
            cleanup { pointerLockControl.markClosed() }
            // The controller is the sole path that transfers an unreleased display lease to recovery.
            // isClosed and controller idempotence keep that transfer single-add on the AppKit main thread.
            cleanup {
                val failures = chrome.closeExclusive()
                if (failures.isNotEmpty()) {
                    throw IllegalStateException(
                        "exclusive fullscreen cleanup failed: ${failures.joinToString("; ")}",
                    )
                }
            }
            // The tracking owner retains both view and window, and both delegates are assign. Tear
            // them down while their native peers are alive, then revoke the managed view before the
            // window's own retain is released.
            cleanup { pointerTracking.close() }
            cleanup { windowDelegate.close() }
            cleanup { native.orderOut(MemorySegment.NULL) }
            cleanup { native.close() }
            cleanup { inputView.close() }
            // Balances the retain taken by `allocate` at creation, since `releasedWhenClosed` is off.
            cleanup { ObjCRuntime.release(native.ptr) }
            // The cursor owners are per window and are no longer needed after the view dies.
            cleanup { cursorControl.close() }
            failure?.let { throw it }
        }
    }

    internal companion object {
        fun create(
            id: WindowId,
            attributes: WindowAttributes,
            pointerLocks: AppKitPointerLockManager,
            exclusiveServices: AppKitExclusiveServices,
            isMainThread: () -> Boolean = { DarwinProcess.isMainThread() },
            allocateWindow: () -> MemorySegment = { ObjCRuntime.allocate("NSWindow") },
            cursorViewFactory: (NSWindow, NSView) -> AppKitCursorView = ::AppKitNativeCursorView,
            onCommandQ: (() -> Unit)? = null,
            onWakeUp: () -> Unit = {},
            logicalKey: AppKitLogicalKey = { _, _ -> null },
        ): RequestResult<AppKitWindow> {
            if (!isMainThread()) {
                return RequestResult.Failure(RequestError.Invalid(WINDOW_REQUEST_WRONG_THREAD))
            }
            if (!attributes.surfaceRequirements.layerBacked) {
                return RequestResult.Failure(RequestError.Unsupported(LAYER_BACKED_REQUIRED))
            }
            // Refused before the autorelease pool and the window allocation: no native resource
            // exists yet when a non-empty appId is turned down.
            validateCreationAttributes(attributes)?.let { error ->
                return RequestResult.Failure(error)
            }
            return autoreleasePool {
                val requestedFullscreen = attributes.fullscreen
                val exclusiveRequest = requestedFullscreen as? FullscreenMode.Exclusive
                // Refuse unsupported or invisible intents before allocating a window or capturing a display.
                if (exclusiveRequest != null && !exclusiveServices.isMacOs26OrLater()) {
                    return RequestResult.Failure(RequestError.Unsupported(EXCLUSIVE_FULLSCREEN))
                }
                if (requestedFullscreen is FullscreenMode.Borderless && !attributes.resizable) {
                    return RequestResult.Failure(RequestError.Invalid(NOT_RESIZABLE_FULLSCREEN))
                }
                if (exclusiveRequest != null && !attributes.visible) {
                    return RequestResult.Failure(RequestError.Invalid(EXCLUSIVE_NOT_VISIBLE))
                }
                if (requestedFullscreen != null && !attributes.visible) {
                    return RequestResult.Failure(RequestError.Invalid(NOT_VISIBLE_FULLSCREEN))
                }

                val allocated = allocateWindow()

                fun cleanup(error: Throwable, action: () -> Unit) {
                    try {
                        action()
                    } catch (cleanup: Throwable) {
                        error.addSuppressed(cleanup)
                    }
                }

                val initialized = try {
                    NSWindow(allocated).initWithContentRect_styleMask_backing_defer(
                        CGRect(CGPoint(0.0, 0.0), CGSize(attributes.size.width, attributes.size.height)),
                        styleMaskFor(attributes.decorations, attributes.resizable),
                        NSBackingStoreType.NSBackingStoreBuffered,
                        false,
                    )
                } catch (error: Throwable) {
                    cleanup(error) { ObjCRuntime.release(allocated) }
                    return RequestResult.Failure(
                        RequestError.Platform(0L, error.message ?: "window creation failed"),
                    )
                }
                if (initialized == MemorySegment.NULL) {
                    // `-init` consumes the allocation on failure; giving the `+1` back would be a
                    // second release of the same object.
                    return RequestResult.Failure(
                        RequestError.Platform(0L, "NSWindow initWithContentRect returned nil"),
                    )
                }

                var nativeRef: NSWindow? = null
                var input: AppKitWindowInput? = null
                var inputView: AppKitInputView? = null
                var cursorControl: AppKitCursor? = null
                var pointerLockControl: AppKitWindowPointerLock? = null
                var windowDelegate: AppKitWindowDelegate? = null
                var pointerTracking: ObjCPointerTracking? = null
                var createdWindow: AppKitWindow? = null
                var closeCannotSpendAlloc = false

                try {
                    val nativeWindow = NSWindow(initialized).also { nativeRef = it }
                    // `alloc` gave this window one retain that the caller owns. AppKit would otherwise
                    // spend it inside `-[NSWindow close]`, which makes the release depend on a flag
                    // rather than on this code; take it explicitly in `close()` instead.
                    nativeWindow.setReleasedWhenClosed(false)
                    closeCannotSpendAlloc = true
                    nativeWindow.setTitleConfined(attributes.title)
                    attributes.minSize?.let {
                        nativeWindow.setContentMinSize(NSSize(it.width, it.height))
                    }
                    nativeWindow.setCollectionBehavior(
                        collectionBehaviorFor(nativeWindow.collectionBehavior(), attributes.resizable),
                    )
                    // Game and debug windows must stay independent even when the user's global
                    // AppleWindowTabbingMode=always preference would merge a newly ordered-front
                    // window into an existing tab group (shared frame, tab bar, new tab becomes
                    // key). Disallow tabbing here, before the window is ever ordered front.
                    nativeWindow.setTabbingMode(NSWindowTabbingMode.NSWindowTabbingModeDisallowed)

                    val scale = ScaleFactor(nativeWindow.backingScaleFactor().coerceAtLeast(1.0))
                    val newInput = AppKitWindowInput(onCommandQ, logicalKey).also { input = it }
                    val cursor = AppKitCursor().also { cursorControl = it }
                    val pointerLock = pointerLocks.forWindow(id).also { pointerLockControl = it }
                    val managedInput = AppKitInputView(nativeWindow, newInput, cursor).also { inputView = it }
                    val contentView = managedInput.view
                    val frame = NSView(nativeWindow.contentView()).frame()
                    nativeWindow.setContentView(contentView.ptr)
                    contentView.setFrame(frame)
                    nativeWindow.setInitialFirstResponder(contentView.ptr)
                    cursor.attachView(cursorViewFactory(nativeWindow, contentView))

                    val initialSizePx = attributes.size.toPhysical(scale)
                    val layer = AppKitLayers.install(contentView, scale.value, initialSizePx)
                    val delegate = AppKitWindowDelegate(
                        nativeWindow,
                        onClose = newInput::requestClose,
                        onFocus = { focused ->
                            newInput.onFocus(focused)
                            if (focused) cursor.onFocus(focused)
                            // onFocus(false) already cancelled the local composition; the native
                            // cancel runs after it so any callback it triggers finds cleared state
                            // and emits no stale commit, and focus regain has nothing to replay.
                            if (!focused) managedInput.discardMarkedText()
                            pointerLock.onFocus(focused)
                        },
                    ).also { windowDelegate = it }
                    val tracking = contentView.installPointerTracking(nativeWindow).also {
                        pointerTracking = it
                    }
                    val chrome = AppKitChrome(
                        native = nativeWindow,
                        initialTitle = attributes.title,
                        initialDecorations = attributes.decorations,
                        initialResizable = attributes.resizable,
                        initialVisible = attributes.visible,
                        initialFullscreen = requestedFullscreen is FullscreenMode.Borderless,
                        initialActivateOnShow = attributes.activateOnShow,
                        exclusiveServices = exclusiveServices,
                        isMainThread = isMainThread,
                    )
                    val surface = AppKitSurfaceHost(
                        layer = NativeAddress(layer.address()),
                        sizePx = initialSizePx,
                        scale = scale,
                    )
                    val created = AppKitWindow(
                        id = id,
                        native = nativeWindow,
                        contentView = contentView,
                        layer = layer,
                        input = newInput,
                        inputView = managedInput,
                        cursorControl = cursor,
                        pointerLockControl = pointerLock,
                        windowDelegate = delegate,
                        pointerTracking = tracking,
                        surfaceHost = surface,
                        chrome = chrome,
                        isMainThread = isMainThread,
                        onWakeUp = onWakeUp,
                    )
                    createdWindow = created

                    // The opening exclusive snapshot must contain the requested level, not the AppKit default.
                    if (exclusiveRequest != null) {
                        chrome.level = attributes.level
                    }
                    if (attributes.visible) {
                        if (attributes.activateOnShow) {
                            nativeWindow.makeKeyAndOrderFront(MemorySegment.NULL)
                            nativeWindow.orderFrontRegardless()
                            check(nativeWindow.makeFirstResponder(contentView.ptr)) {
                                "AppKit refused the managed content view as first responder"
                            }
                        } else {
                            // Shown without being made key; setInitialFirstResponder still lets a
                            // later native click focus the interactive view.
                            nativeWindow.orderFrontRegardless()
                        }
                    }
                    when (requestedFullscreen) {
                        FullscreenMode.Borderless -> nativeWindow.toggleFullScreen(MemorySegment.NULL)
                        is FullscreenMode.Exclusive -> {
                            val entered = chrome.enterExclusive(
                                requireNotNull(exclusiveRequest),
                                visible = nativeWindow.isVisible(),
                            )
                            if (entered is RequestResult.Failure) {
                                val closeFailure = try {
                                    created.close()
                                    null
                                } catch (error: Throwable) {
                                    error
                                }
                                if (closeFailure != null) {
                                    return RequestResult.Failure(
                                        RequestError.Platform(
                                            0L,
                                            "${entered.error.message}; exclusive creation cleanup: " +
                                                (closeFailure.message ?: closeFailure.toString()),
                                        ),
                                    )
                                }
                                return entered
                            }
                        }
                        null -> Unit
                    }
                    if (exclusiveRequest == null) {
                        chrome.level = attributes.level
                    }
                    return RequestResult.Success(created)
                } catch (error: Throwable) {
                    val created = createdWindow
                    if (created != null) {
                        cleanup(error) { created.close() }
                    } else {
                        cursorControl?.markClosed()
                        cleanup(error) { pointerLockControl?.markClosed() }
                        cleanup(error) { pointerTracking?.close() }
                        cleanup(error) { windowDelegate?.close() }
                        cleanup(error) { inputView?.close() }
                        cleanup(error) { input?.close() }
                        val nativeWindow = nativeRef
                        if (nativeWindow != null && closeCannotSpendAlloc) {
                            cleanup(error) { nativeWindow.close() }
                        }
                        cleanup(error) { cursorControl?.close() }
                        cleanup(error) { ObjCRuntime.release(initialized) }
                    }
                    return RequestResult.Failure(
                        RequestError.Platform(0L, error.message ?: "window creation failed"),
                    )
                }
            }
        }
    }
}

/**
 * The AppKit style mask a pair of chrome intents asks for.
 *
 * `NSWindowStyleMaskBorderless` is `0`, so treating it as "no decorations, therefore no mask" loses
 * the resizable bit on every borderless window. AppKit keeps the two bits independent and a
 * borderless resizable window is a legal style; what the conformance driver checks is the resulting
 * mask read back from the window, not a user drag.
 *
 * The mask is computed from the two intents as a whole because it is a lossy encoding of them:
 * turning decorations on adds the title bar and its buttons, it does not restore a resizable bit that
 * was never there.
 */
internal fun styleMaskFor(decorations: Boolean, resizable: Boolean): NSWindowStyleMask {
    var mask = NSWindowStyleMask.NSWindowStyleMaskBorderless.rawValue
    if (decorations) {
        mask = mask or NSWindowStyleMask.NSWindowStyleMaskTitled.rawValue
        mask = mask or NSWindowStyleMask.NSWindowStyleMaskClosable.rawValue
        mask = mask or NSWindowStyleMask.NSWindowStyleMaskMiniaturizable.rawValue
    }
    if (resizable) mask = mask or NSWindowStyleMask.NSWindowStyleMaskResizable.rawValue
    return NSWindowStyleMask(mask)
}

/**
 * `toggleFullScreen:` is a no-op without `NSWindowCollectionBehaviorFullScreenPrimary`, even when
 * the window is active, key, visible and resizable. The bit follows the mutable chrome intent too:
 * a fixed-size window can become resizable after its creation.
 */
internal fun collectionBehaviorFor(
    current: NSWindowCollectionBehavior,
    resizable: Boolean,
): NSWindowCollectionBehavior {
    val fullScreenPrimary =
        NSWindowCollectionBehavior.NSWindowCollectionBehaviorFullScreenPrimary.rawValue
    val raw = if (resizable) {
        current.rawValue or fullScreenPrimary
    } else {
        current.rawValue and fullScreenPrimary.inv()
    }
    return NSWindowCollectionBehavior(raw)
}

/**
 * The events a geometry change implies.
 *
 * The contract splits a move between displays in two: [WindowEvent.Resized] is about the logical
 * size, [WindowEvent.ScaleFactorChanged] about the ratio, and the two do not vary together. A move
 * from a 2x screen to a 1x one halves the drawable size while the layout size stays put; a resize by
 * the user changes both at a constant factor. [WindowEvent.Surface] tracks the drawable size, which
 * is what a swapchain reads.
 */
internal fun windowGeometryEvents(
    previousSizePx: PhysicalSize,
    previousScale: ScaleFactor,
    sizePx: PhysicalSize,
    scale: ScaleFactor,
): List<WindowEvent> {
    if (sizePx == previousSizePx && scale == previousScale) return emptyList()

    val events = ArrayList<WindowEvent>(3)
    if (scale != previousScale) {
        events += WindowEvent.ScaleFactorChanged(scale, sizePx)
    }
    val sizeLogical = sizePx.toLogical(scale)
    if (sizeLogical != previousSizePx.toLogical(previousScale)) {
        events += WindowEvent.Resized(sizeLogical, scale)
    }
    if (sizePx != previousSizePx) {
        events += WindowEvent.Surface(SurfaceEvent.Resized(sizePx, scale))
    }
    return events
}

private const val LAYER_BACKED_REQUIRED: String = "AppKit requires a layer-backed surface"

internal const val APP_ID_UNSUPPORTED: String =
    "AppKit has no application identity to set on a window: a non-empty appId is not implemented"

/**
 * Creation attributes AppKit cannot honour, checked before the autorelease pool and the window
 * allocation so a refused request never creates a native resource.
 *
 * AppKit has no application-identity concept to set on an `NSWindow`, so a non-empty
 * [WindowAttributes.appId] is refused with [RequestError.Unsupported] instead of being ignored.
 * The empty default is accepted; [WindowAttributes.activateOnShow] stays honoured and is not
 * part of this gate.
 */
internal fun validateCreationAttributes(attributes: WindowAttributes): RequestError? {
    if (attributes.appId.isNotEmpty()) {
        return RequestError.Unsupported(APP_ID_UNSUPPORTED)
    }
    return null
}

private const val EXCLUSIVE_FULLSCREEN: String =
    "AppKit exclusive fullscreen requires macOS 26 or later"

internal const val WINDOW_REQUEST_WRONG_THREAD: String =
    "AppKit window requests must run on the process main thread"

private const val EXCLUSIVE_NOT_VISIBLE: String =
    "exclusive fullscreen requires a visible window"

private const val EXCLUSIVE_ACTIVE: String =
    "exclusive fullscreen is active; call setFullscreen(null) before requesting borderless fullscreen"

private const val EXCLUSIVE_BORDERLESS_ACTIVE: String =
    "borderless fullscreen is active; call setFullscreen(null) before requesting exclusive fullscreen"

private const val EXCLUSIVE_GEOMETRY_ACTIVE: String =
    "exclusive fullscreen is active or recovering; call setFullscreen(null) before changing window geometry"

private const val NOT_RESIZABLE_FULLSCREEN: String =
    "AppKit enters fullscreen only from a resizable window"

private const val NOT_VISIBLE_FULLSCREEN: String =
    "AppKit enters fullscreen only from a visible window"

/**
 * The surface a window currently exposes.
 *
 * [current] stays non-`null` for the whole life of the window and drops to `null` when it is closed:
 * the content view keeps the layer alive until then, and the release in [AppKitWindow.close] frees
 * it. Handing back a pointer to freed memory would be worse than handing back nothing.
 */
internal class AppKitSurfaceHost(
    layer: NativeAddress,
    sizePx: PhysicalSize,
    scale: ScaleFactor,
) : SurfaceHost {
    override var current: NativeSurface? = NativeSurface.MetalLayer(layer)
        private set

    override var sizePx: PhysicalSize = sizePx
        private set

    override var scale: ScaleFactor = scale
        private set

    override val sizeLogical: LogicalSize get() = sizePx.toLogical(scale)

    override val insets: Insets get() = Insets.ZERO

    fun update(newSizePx: PhysicalSize, newScale: ScaleFactor) {
        sizePx = newSizePx
        scale = newScale
    }

    /** Called by [AppKitWindow.close] once the layer it points at is about to be released. */
    fun invalidate() {
        current = null
    }
}

/**
 * The chrome of one window.
 *
 * The two style intents are kept here rather than read back from `-styleMask`, because a mask is a
 * lossy encoding of them: `decorations = false` and `resizable = false` both read as "bit clear",
 * and a consumer that turns decorations off would silently turn resizing off with them.
 *
 * [AppKitWindow.close] releases the `NSWindow`, so every member asks [closed] before sending it a
 * message. The members that return a [RequestResult] report [RequestError.Invalid], as the contract
 * asks; the `var`s have nowhere to report, so they do nothing and keep answering from the last state
 * the window had.
 */
internal class AppKitChrome(
    private val native: NSWindow,
    initialTitle: String,
    initialDecorations: Boolean,
    initialResizable: Boolean,
    initialVisible: Boolean,
    initialFullscreen: Boolean,
    initialActivateOnShow: Boolean = true,
    private val exclusiveServices: AppKitExclusiveServices,
    private val isMainThread: () -> Boolean = { DarwinProcess.isMainThread() },
    private val mainDisplayHeight: () -> Double = ::readMainDisplayHeight,
) : WindowChrome {
    private var titleText: String = initialTitle
    private var decorated: Boolean = initialDecorations
    private var resizeable: Boolean = initialResizable
    private var visibleNow: Boolean = initialVisible
    private val activateOnShow: Boolean = initialActivateOnShow
    private val fullscreen: FullscreenIntent = FullscreenIntent(initialFullscreen)
    private val exclusiveController = AppKitExclusiveController(
        window = native,
        services = exclusiveServices,
        borderlessActive = { fullscreen.isRequested },
    )
    private val exclusiveControlled: Boolean
        get() = exclusiveController.isActive || exclusiveController.isRecovery
    private var levelNow: WindowLevel = WindowLevel.NORMAL
    private var closed: Boolean = false

    /** Called by [AppKitWindow.close] before the `NSWindow` is released. */
    fun markClosed() {
        closed = true
    }

    /** Enters creation-time exclusive mode only after the native window is visible. */
    fun enterExclusive(
        request: FullscreenMode.Exclusive,
        visible: Boolean,
    ): RequestResult<Unit> {
        if (!isMainThread()) {
            return RequestResult.Failure(RequestError.Invalid(WINDOW_REQUEST_WRONG_THREAD))
        }
        if (exclusiveController.isRecovery) {
            // Controller.enter checks these guards before retrying Recovery cleanup. Keep that order
            // while splitting cleanup from presentation so deferred intent can be flushed between them.
            if (closed) return closedWindow()
            if (!exclusiveServices.isMacOs26OrLater()) {
                return RequestResult.Failure(RequestError.Unsupported(EXCLUSIVE_FULLSCREEN))
            }
            if (!visible) {
                return RequestResult.Failure(RequestError.Invalid(EXCLUSIVE_NOT_VISIBLE))
            }
            if (fullscreen.isRequested) {
                return RequestResult.Failure(RequestError.Invalid(EXCLUSIVE_BORDERLESS_ACTIVE))
            }
            val restored = restoreExclusive()
            if (restored is RequestResult.Failure) return restored
            // A visibility flush may have hidden the window; the controller must recheck live state.
            return exclusiveController.enter(request, native.isVisible())
        }
        return exclusiveController.enter(request, visible)
    }

    /** Called on the AppKit main thread after pointer-lock cleanup and before native teardown. */
    fun closeExclusive(): List<String> {
        check(DarwinProcess.isMainThread()) { "exclusive fullscreen requires the AppKit main thread" }
        return exclusiveController.close()
    }

    /**
     * Called on every turn of the loop by [AppKitWindow.pollEvents], which reads the style mask
     * anyway: this is where a transition driven by the system UI reaches the tracked intent.
     */
    fun observeFullscreen(reportedFullscreen: Boolean) {
        val changed = fullscreen.observe(reportedFullscreen)
        if (fullscreen.consumeReconciliation()) native.toggleFullScreen(MemorySegment.NULL)
        if (changed && !reportedFullscreen) applyStyleMask()
    }

    override var title: String
        get() {
            if (closed) return titleText
            checkMainThread()
            return titleText
        }
        set(value) {
            if (closed || value == titleText) return
            checkMainThread()
            titleText = value
            native.setTitleConfined(value)
        }

    override var visible: Boolean
        get() {
            if (closed) return visibleNow
            checkMainThread()
            return if (exclusiveControlled) visibleNow else native.isVisible()
        }
        set(value) {
            if (closed) return
            checkMainThread()
            visibleNow = value
            if (!exclusiveControlled) setNativeVisible(value)
        }

    override var resizable: Boolean
        get() {
            if (closed) return resizeable
            checkMainThread()
            return resizeable
        }
        set(value) {
            if (closed || value == resizeable) return
            checkMainThread()
            resizeable = value
            applyStyleMask()
        }

    override var decorations: Boolean
        get() {
            if (closed) return decorated
            checkMainThread()
            return decorated
        }
        set(value) {
            if (closed || value == decorated) return
            checkMainThread()
            decorated = value
            applyStyleMask()
        }

    override var level: WindowLevel
        get() {
            if (closed) return levelNow
            checkMainThread()
            return if (exclusiveControlled) levelNow else nativeLevel()
        }
        set(value) {
            if (closed) return
            checkMainThread()
            levelNow = value
            if (!exclusiveControlled) native.setLevel(nativeLevelOf(value))
        }

    override fun setPosition(position: LogicalPosition): RequestResult<Unit> {
        if (closed) return closedWindow()
        if (!isMainThread()) return wrongThread()
        if (exclusiveControlled) {
            return RequestResult.Failure(RequestError.Invalid(EXCLUSIVE_GEOMETRY_ACTIVE))
        }
        val point = appKitTopLeft(position, mainDisplayHeight())
            ?: return RequestResult.Failure(
                RequestError.Invalid("position must be finite and the main display height must be positive"),
            )
        native.setFrameTopLeftPoint(NSPoint(point.x, point.y))
        return RequestResult.Success(Unit)
    }

    override fun setMinSize(size: LogicalSize?): RequestResult<Unit> {
        if (closed) return closedWindow()
        if (!isMainThread()) return wrongThread()
        if (exclusiveControlled) {
            return RequestResult.Failure(RequestError.Invalid(EXCLUSIVE_GEOMETRY_ACTIVE))
        }
        native.setContentMinSize(NSSize(size?.width ?: 0.0, size?.height ?: 0.0))
        return RequestResult.Success(Unit)
    }

    override fun setMaxSize(size: LogicalSize?): RequestResult<Unit> {
        if (closed) return closedWindow()
        if (!isMainThread()) return wrongThread()
        if (exclusiveControlled) {
            return RequestResult.Failure(RequestError.Invalid(EXCLUSIVE_GEOMETRY_ACTIVE))
        }
        // AppKit has no "unset": the documented way to remove a maximum is to set an effectively
        // unreachable one.
        native.setContentMaxSize(NSSize(size?.width ?: UNBOUNDED, size?.height ?: UNBOUNDED))
        return RequestResult.Success(Unit)
    }

    override fun setFullscreen(mode: FullscreenMode?): RequestResult<Unit> {
        if (closed) return closedWindow()
        if (!isMainThread()) {
            return RequestResult.Failure(RequestError.Invalid(WINDOW_REQUEST_WRONG_THREAD))
        }
        return when {
            mode is FullscreenMode.Exclusive -> enterExclusive(mode, native.isVisible())
            mode == FullscreenMode.Borderless && exclusiveControlled ->
                RequestResult.Failure(RequestError.Invalid(EXCLUSIVE_ACTIVE))
            mode == null && exclusiveControlled -> restoreExclusive()
            mode != null && !resizeable ->
                RequestResult.Failure(RequestError.Invalid(NOT_RESIZABLE_FULLSCREEN))
            mode != null && !native.isVisible() ->
                RequestResult.Failure(RequestError.Invalid(NOT_VISIBLE_FULLSCREEN))
            // `toggleFullScreen:` animates and only adds `NSWindowStyleMaskFullScreen` when the
            // animation ends, so reading the mask back would make a second call made in the same frame
            // see "not fullscreen" and toggle again. The intent is tracked instead; a repeated intent
            // is a no-op and a contradictory one waits for the single toggle already in flight.
            !fullscreen.request(mode != null) -> RequestResult.Success(Unit)
            else -> {
                native.toggleFullScreen(MemorySegment.NULL)
                RequestResult.Success(Unit)
            }
        }
    }

    private fun closedWindow(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid("the window is closed"))

    private fun wrongThread(): RequestResult.Failure =
        RequestResult.Failure(RequestError.Invalid(WINDOW_REQUEST_WRONG_THREAD))

    private fun checkMainThread() {
        check(isMainThread()) { WINDOW_REQUEST_WRONG_THREAD }
    }

    private fun nativeLevel(): WindowLevel = when (native.level()) {
        FLOATING_LEVEL -> WindowLevel.ALWAYS_ON_TOP
        BELOW_NORMAL_LEVEL -> WindowLevel.ALWAYS_ON_BOTTOM
        else -> WindowLevel.NORMAL
    }

    /** Defer style writes during exclusive control and until every borderless transition settles. */
    private fun applyStyleMask() {
        if (exclusiveControlled || fullscreen.isTransitionPending || fullscreen.isRequested ||
            native.styleMask().contains(NSWindowStyleMask.NSWindowStyleMaskFullScreen)
        ) {
            return
        }
        native.setStyleMask(styleMaskFor(decorated, resizeable))
        native.setCollectionBehavior(collectionBehaviorFor(native.collectionBehavior(), resizeable))
    }

    private fun restoreExclusive(): RequestResult<Unit> {
        val result = exclusiveController.exit()
        if (result is RequestResult.Success) flushExclusiveChrome()
        return result
    }

    /** Reconcile latent intent once with the certified restored window, never a live presentation. */
    private fun flushExclusiveChrome() {
        val currentStyle = native.styleMask()
        val desiredStyle = styleMaskFor(decorated, resizeable)
        val currentCollection = native.collectionBehavior()
        val desiredCollection = collectionBehaviorFor(currentCollection, resizeable)
        val restoredFrame = if (currentStyle != desiredStyle) native.frame() else null
        if (currentStyle != desiredStyle || currentCollection != desiredCollection) {
            applyStyleMask()
            // Decoration changes can resize the outer frame; preserve the certified restored frame.
            if (restoredFrame != null && native.styleMask() != currentStyle) {
                native.setFrame_display_animate(restoredFrame, true, false)
            }
        }
        val desiredLevel = nativeLevelOf(levelNow)
        if (native.level() != desiredLevel) native.setLevel(desiredLevel)
        if (native.isVisible() != visibleNow) setNativeVisible(visibleNow)
    }

    private fun setNativeVisible(value: Boolean) {
        if (value) {
            if (activateOnShow) {
                native.makeKeyAndOrderFront(MemorySegment.NULL)
            }
            native.orderFrontRegardless()
        } else {
            native.orderOut(MemorySegment.NULL)
        }
    }

    private fun nativeLevelOf(level: WindowLevel): Long = when (level) {
        WindowLevel.NORMAL -> NORMAL_LEVEL
        WindowLevel.ALWAYS_ON_TOP -> FLOATING_LEVEL
        WindowLevel.ALWAYS_ON_BOTTOM -> BELOW_NORMAL_LEVEL
    }

    private companion object {
        const val UNBOUNDED: Double = 100_000.0

        // AppKit names its levels after these two: `NSNormalWindowLevel` and `NSFloatingWindowLevel`
        // are `static const` copies of the Core Graphics macros, so the macros are the definition.
        val NORMAL_LEVEL: Long = kCGNormalWindowLevel().toLong()
        val FLOATING_LEVEL: Long = kCGFloatingWindowLevel().toLong()

        /** AppKit has no named level below normal; stacking behind is one below it. */
        val BELOW_NORMAL_LEVEL: Long = NORMAL_LEVEL - 1
    }
}
