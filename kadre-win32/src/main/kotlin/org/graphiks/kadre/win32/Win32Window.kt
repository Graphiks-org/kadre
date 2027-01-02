package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import org.graphiks.kadre.CursorControl
import org.graphiks.kadre.FullscreenMode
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
import org.graphiks.kffi.win32.generated.DefWindowProcW
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.GetModuleHandleW
import org.graphiks.kffi.win32.generated.InvalidateRect
import org.graphiks.kffi.win32.generated.PostMessageW
import org.graphiks.kffi.win32.generated.SetWindowPos
import org.graphiks.kffi.win32.generated.tagRECT
import org.graphiks.kffi.win32.managed.Win32Keyboard
import org.graphiks.kffi.win32.managed.Win32ManagedWindow
import org.graphiks.kffi.win32.managed.Win32WindowOperations
import org.graphiks.kffi.win32.managed.Win32RawInputFlags
import org.graphiks.kffi.win32.managed.Win32WindowProperties

/** An owned HWND and the lifecycle of its NativeSurface.Win32. */
internal class Win32Window private constructor(
    override val id: WindowId,
    private val attributes: WindowAttributes,
    private val ownerThread: Thread,
    private val deliver: (Win32Window, WindowEvent) -> Unit,
    private val wakeUp: () -> Unit,
    private val pointerLocks: Win32PointerLockManager,
    private val textRuntime: Win32TextRuntime?,
    exclusiveServices: Win32ExclusiveServices? = null,
    private val onSuspendWindowsChanged: () -> Unit = {},
) : Window {
    private lateinit var native: Win32ManagedWindow
    private var surfaceHost: Win32SurfaceHost? = null
    private val windowChrome = Win32WindowChrome(this, attributes)
    private val fullscreenController = Win32FullscreenController(this, windowChrome, exclusiveServices)
    private val keyboardInput = Win32KeyboardInput()
    private var textInput: Win32TextInput? = null
    private var textCleanupFailure: Throwable? = null
    private var pointerInput: Win32PointerInput? = null
    private var cursorControl: Win32CursorControl? = null
    private var pointerLockControl: Win32WindowPointerLock? = null

    override val surface: SurfaceHost
        get() = checkNotNull(surfaceHost) { "the Win32 surface is not initialized" }

    override val chrome: WindowChrome get() = windowChrome

    override val pointerLock: PointerLock?
        get() = pointerLockControl

    override val cursor: CursorControl?
        get() = cursorControl

    internal val hwnd: Long get() = native.hwnd

    internal val currentScale: ScaleFactor get() = scaleFactor(currentDpi)

    internal val isBorderlessFullscreen: Boolean get() = fullscreenController.isActive
    internal val isFullscreenControlled: Boolean
        get() = isBorderlessFullscreen || fullscreenController.isExclusiveControlled

    internal fun setFullscreen(mode: FullscreenMode?): RequestResult<Unit> =
        fullscreenController.setFullscreen(mode)

    internal var isClosed: Boolean = false
        private set

    private var currentDpi: Int = DEFAULT_DPI
    private var trackLimitsReady: Boolean = false
    private var cleanupStarted: Boolean = false
    private var started: Boolean = false
    private val pendingCreation: MutableList<WindowEvent> = mutableListOf()

    private var redrawEventQueued: Boolean = false
    private var closePosted: Boolean = false
    private var closeEventQueued: Boolean = false
    private var lossEmitted: Boolean = false
    private var lossEventQueued: Boolean = false

    override fun requestRedraw() {
        if (isClosed || redrawEventQueued) return
        checkOwnerThread()
        val invalidated = InvalidateRect(MemorySegment.ofAddress(hwnd), MemorySegment.NULL, 0)
        if (invalidated == 0) {
            throw IllegalStateException("InvalidateRect failed: ${GetLastError()}")
        }
        wakeUp()
    }

    override fun requestClose() {
        if (isClosed || closePosted) return
        checkOwnerThread()
        closePosted = true
        val posted = PostMessageW(
            MemorySegment.ofAddress(hwnd),
            Win32ManagedWindow.WM_CLOSE,
            0L,
            0L,
        )
        if (posted == 0) {
            closePosted = false
            throw IllegalStateException("PostMessageW(WM_CLOSE) failed: ${GetLastError()}")
        }
        wakeUp()
    }

    override fun close() {
        if (cleanupStarted) return
        checkOwnerThread()
        cleanupStarted = true
        fullscreenController.closeBorderless()
        enqueueLoss()
        onSuspendWindowsChanged()
        var failure: Throwable? = textCleanupFailure
        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        keyboardInput.clear()
        cursorControl?.markClosed()
        cleanup { pointerLockControl?.markClosed() }
        cleanup {
            val failures = fullscreenController.closeExclusive()
            if (failures.isNotEmpty()) {
                throw IllegalStateException(failures.joinToString("; "))
            }
        }
        cleanup { pointerInput?.close() }
        cleanup { native.close() }
        cleanup { cursorControl?.close() }
        failure?.let { throw it }
    }

    internal fun checkOwnerThread() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 windows are confined to their creating thread"
        }
    }

    internal fun setNativeVisible(visible: Boolean) {
        checkOwnerThread()
        if (!visible) pointerLockControl?.onVisibilityChanged(false)
        try {
            native.setVisible(visible)
        } finally {
            onSuspendWindowsChanged()
        }
    }

    internal fun updateStyle(resizable: Boolean, decorations: Boolean) {
        checkOwnerThread()
        val snapshot = Win32WindowProperties.read(hwnd)
        val targetStyle = win32WindowStyle(snapshot.style, resizable, decorations)
        if (targetStyle == snapshot.style) return
        if (snapshot.minimized || snapshot.clientWidth <= 0 || snapshot.clientHeight <= 0) {
            Win32WindowProperties.setStyle(hwnd, targetStyle)
            Win32WindowProperties.setBounds(hwnd, frameChanged = true)
        } else {
            val outer = Win32WindowProperties.outerSize(
                hwnd,
                snapshot.clientWidth,
                snapshot.clientHeight,
                targetStyle,
            )
            Win32WindowProperties.setStyle(hwnd, targetStyle)
            Win32WindowProperties.setBounds(
                hwnd,
                width = outer.width,
                height = outer.height,
                frameChanged = true,
            )
        }
        reconcileGeometry()
    }

    internal fun setOuterPosition(x: Int, y: Int) {
        checkOwnerThread()
        Win32WindowProperties.setBounds(hwnd, x = x, y = y)
        reconcileGeometry()
    }

    internal fun applyWindowLevel(level: WindowLevel) {
        checkOwnerThread()
        when (level) {
            WindowLevel.NORMAL -> {
                if (Win32WindowOperations.readTopmost(hwnd)) {
                    Win32WindowOperations.setTopmost(hwnd, false)
                } else {
                    setZOrder(HWND_TOP)
                }
            }
            WindowLevel.ALWAYS_ON_TOP -> Win32WindowOperations.setTopmost(hwnd, true)
            WindowLevel.ALWAYS_ON_BOTTOM -> {
                if (Win32WindowOperations.readTopmost(hwnd)) {
                    Win32WindowOperations.setTopmost(hwnd, false)
                }
                setZOrder(HWND_BOTTOM)
                check(!Win32WindowOperations.readTopmost(hwnd)) {
                    "the Win32 window remained topmost after requesting the bottom Z-order"
                }
            }
        }
    }

    internal fun applyTrackLimits(hwnd: Long, lParam: Long) {
        if (trackLimitsReady && !isFullscreenControlled) {
            windowChrome.applyTrackLimits(hwnd, lParam)
        }
    }

    /** Created is queued before every message received while CreateWindowExW was in flight. */
    internal fun start() {
        check(!started) { "the Win32 window has already started" }
        check(!isClosed) { "a destroyed Win32 window cannot start" }
        reconcileGeometry()
        started = true
        deliver(this, createdEvent())
        val buffered = pendingCreation.filterNot(::isGeometryEvent)
        pendingCreation.clear()
        buffered.forEach { event -> deliver(this, event) }
    }

    internal fun shouldDeliver(event: WindowEvent): Boolean = when (event) {
        WindowEvent.RedrawRequested -> !isClosed && redrawEventQueued
        WindowEvent.CloseRequested -> !isClosed && closeEventQueued
        is WindowEvent.Resized -> !isClosed && isCurrentGeometry(event)
        is WindowEvent.ScaleFactorChanged -> !isClosed && isCurrentGeometry(event)
        is WindowEvent.Surface -> when (event.event) {
            SurfaceEvent.Lost -> lossEventQueued
            is SurfaceEvent.Created -> !isClosed
            is SurfaceEvent.Resized -> !isClosed && isCurrentGeometry(event)
        }
        else -> !isClosed
    }

    /** Reset coalescing before the application callback so reentrant requests form a new batch. */
    internal fun markDelivered(event: WindowEvent) {
        when (event) {
            WindowEvent.RedrawRequested -> redrawEventQueued = false
            WindowEvent.CloseRequested -> closeEventQueued = false
            is WindowEvent.Surface -> {
                if (event.event == SurfaceEvent.Lost) {
                    lossEventQueued = false
                    isClosed = true
                }
            }
            else -> Unit
        }
    }

    private fun attach(created: Win32ManagedWindow) {
        native = created
        pointerInput = Win32PointerInput(created.hwnd)
        cursorControl = Win32CursorControl(
            hwnd = created.hwnd,
            ownerThread = ownerThread,
            isWindowClosed = { isClosed },
        )
        pointerLockControl = pointerLocks.forWindow(id, created.hwnd)
        val initial = Win32WindowProperties.read(created.hwnd)
        currentDpi = initial.dpi
        val initialScale = currentScale
        val targetStyle = win32WindowStyle(
            initial.style,
            attributes.resizable,
            attributes.decorations,
        )
        validateMinimumSize(created.hwnd, initialScale, targetStyle)
        trackLimitsReady = true
        if (targetStyle != initial.style) {
            Win32WindowProperties.setStyle(created.hwnd, targetStyle)
        }
        val requested = attributes.size.toPhysical(initialScale)
        require(requested.width > 0 && requested.height > 0) {
            "the Win32 client size must be positive, was ${requested.width}x${requested.height}"
        }
        val outer = Win32WindowProperties.outerSize(
            created.hwnd,
            requested.width,
            requested.height,
            targetStyle,
        )
        Win32WindowProperties.setBounds(
            created.hwnd,
            width = outer.width,
            height = outer.height,
            frameChanged = true,
        )
        if (attributes.level != WindowLevel.NORMAL) {
            applyWindowLevel(attributes.level)
        }

        val snapshot = Win32WindowProperties.read(created.hwnd)
        currentDpi = snapshot.dpi
        val hinstance = GetModuleHandleW(MemorySegment.NULL)
        check(hinstance.address() != 0L) { "GetModuleHandleW failed: ${GetLastError()}" }
        surfaceHost = Win32SurfaceHost(
            surface = NativeSurface.Win32(
                hinstance = NativeAddress(hinstance.address()),
                hwnd = NativeAddress(created.hwnd),
            ),
            sizePx = PhysicalSize(snapshot.clientWidth, snapshot.clientHeight),
            scale = currentScale,
        )
        textInput = textRuntime?.createInput(created.hwnd, ::enqueue)
        if (attributes.visible) created.setVisible(true)
    }

    private fun createdEvent(): WindowEvent {
        val host = checkNotNull(surfaceHost) { "the Win32 surface is not initialized" }
        val current = checkNotNull(host.current) { "a created Win32 window always has a surface" }
        return WindowEvent.Surface(
            SurfaceEvent.Created(
                surface = current,
                sizePx = host.sizePx,
                scale = host.scale,
            ),
        )
    }

    /** Called by the pump before TranslateMessage; application callbacks still run later. */
    internal fun onKeyboardMessage(message: Win32NativeMessage): Boolean {
        checkOwnerThread()
        if (isClosed || !::native.isInitialized || message.hwnd != hwnd) return false
        if (!isWin32KeyMessage(message.message)) return false
        val snapshot = Win32Keyboard.read(message.wParam.toInt(), message.lParam)
        if (snapshot != null) enqueue(keyboardInput.key(snapshot))
        return textInput?.filterKey(message.message, message.wParam, message.lParam) == true
    }

    private fun onNativeMessage(hwnd: Long, message: Int, wParam: Long, lParam: Long): Long =
        when (message) {
            Win32ManagedWindow.WM_CLOSE -> {
                closePosted = false
                enqueue(WindowEvent.CloseRequested)
                0L
            }
            WM_DESTROY -> {
                enqueueLoss()
                onSuspendWindowsChanged()
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WM_PAINT -> {
                enqueue(WindowEvent.RedrawRequested)
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WM_GETMINMAXINFO -> {
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
                if (!isClosed) applyTrackLimits(hwnd, lParam)
                0L
            }
            WM_MOVE -> {
                val result = DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
                reconcileGeometry()
                result
            }
            WM_SIZE -> {
                val result = DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
                reconcileGeometry()
                result
            }
            WM_WINDOWPOSCHANGED -> {
                val visibilityChange = isVisibilityChange(lParam)
                val result = DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
                if (!isClosed && visibilityChange) onSuspendWindowsChanged()
                result
            }
            WM_CLOAKED_STATE_CHANGED -> {
                val result = DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
                if (!isClosed) onSuspendWindowsChanged()
                result
            }
            WM_DPICHANGED -> {
                val dpi = (wParam and 0xffffL).toInt()
                if (!isClosed && dpi > 0) {
                    currentDpi = dpi
                    if (!isFullscreenControlled) applySuggestedBounds(hwnd, lParam)
                    reconcileGeometry()
                    0L
                } else {
                    DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
                }
            }
            WIN32_WM_SETCURSOR -> {
                val client = (lParam and 0xFFFFL).toInt() == WIN32_HTCLIENT
                if (client && !isClosed && cursorControl?.onSetCursor() == true) {
                    1L
                } else {
                    DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
                }
            }
            WIN32_WM_CAPTURECHANGED -> {
                pointerInput?.onCaptureChanged(lParam)
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            Win32RawInputFlags.WM_INPUT -> {
                if (!isClosed) pointerLockControl?.onRawInput(lParam)
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WIN32_WM_MOUSEMOVE -> {
                if (!isClosed) pointerInput?.onMouseMove(lParam)?.forEach(::enqueue)
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WIN32_WM_MOUSELEAVE -> {
                if (!isClosed) pointerInput?.onMouseLeave()?.forEach(::enqueue)
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WIN32_WM_LBUTTONDOWN,
            WIN32_WM_LBUTTONUP,
            WIN32_WM_RBUTTONDOWN,
            WIN32_WM_RBUTTONUP,
            WIN32_WM_MBUTTONDOWN,
            WIN32_WM_MBUTTONUP,
            WIN32_WM_XBUTTONDOWN,
            WIN32_WM_XBUTTONUP,
            -> {
                if (!isClosed) {
                    pointerInput?.onButton(message, wParam, lParam)?.forEach(::enqueue)
                }
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WIN32_WM_MOUSEWHEEL,
            WIN32_WM_MOUSEHWHEEL,
            -> {
                val input = pointerInput
                val host = surfaceHost
                if (!isClosed && input != null && host != null) {
                    input.onWheel(
                        message,
                        wParam,
                        lParam,
                        host.sizePx.width,
                        host.sizePx.height,
                    ).forEach(::enqueue)
                }
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WIN32_WM_CHAR,
            WIN32_WM_UNICHAR,
            WIN32_WM_IME_CHAR,
            -> {
                val handled = if (!isClosed) {
                    textInput?.handleCharacter(message, wParam, lParam)
                } else {
                    null
                }
                handled ?: DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WIN32_WM_SETFOCUS -> {
                if (!isClosed) {
                    pointerLockControl?.onFocus(true)
                    textInput?.setFocused(true)
                    keyboardInput.onFocus(true).forEach(::enqueue)
                }
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WIN32_WM_KILLFOCUS -> {
                if (!isClosed) {
                    pointerLockControl?.onFocus(false)
                    textInput?.setFocused(false)
                    keyboardInput.onFocus(false).forEach(::enqueue)
                    pointerInput?.onFocusLost()
                }
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            else -> DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
        }

    private fun isVisibilityChange(lParam: Long): Boolean {
        if (lParam == 0L) return true
        val flags = MemorySegment.ofAddress(lParam)
            .reinterpret(WINDOWPOS_BYTE_SIZE)
            .get(ValueLayout.JAVA_INT, WINDOWPOS_FLAGS_OFFSET)
        return flags and (SWP_SHOWWINDOW or SWP_HIDEWINDOW) != 0
    }

    internal fun reconcileGeometry() {
        val host = surfaceHost ?: return
        if (isClosed) return
        val snapshot = Win32WindowProperties.read(hwnd)
        if (snapshot.minimized) {
            pointerLockControl?.onVisibilityChanged(false)
            return
        }
        pointerLockControl?.onGeometryChanged()
        val sizePx = PhysicalSize(snapshot.clientWidth, snapshot.clientHeight)
        val scale = currentScale
        val events = win32GeometryEvents(host.sizePx, host.scale, sizePx, scale)
        if (events.isEmpty()) return
        host.update(sizePx, scale)
        events.forEach(::enqueue)
    }

    private fun applySuggestedBounds(hwnd: Long, lParam: Long) {
        if (lParam == 0L) return
        val rect = tagRECT.reinterpret(MemorySegment.ofAddress(lParam))
        val nativeRect = tagRECT()
        val x = nativeRect.left(rect)
        val y = nativeRect.top(rect)
        val width = checkedExtent(x, nativeRect.right(rect))
        val height = checkedExtent(y, nativeRect.bottom(rect))
        Win32WindowProperties.setBounds(
            hwnd,
            x = x,
            y = y,
            width = width,
            height = height,
            frameChanged = true,
        )
    }

    private fun isCurrentGeometry(event: WindowEvent): Boolean {
        val host = surfaceHost ?: return false
        return when (event) {
            is WindowEvent.Resized ->
                event.scale == host.scale && event.sizeLogical == host.sizeLogical
            is WindowEvent.ScaleFactorChanged ->
                event.scale == host.scale && event.sizePx == host.sizePx
            is WindowEvent.Surface -> {
                val resized = event.event as? SurfaceEvent.Resized
                resized != null && resized.scale == host.scale && resized.sizePx == host.sizePx
            }
            else -> true
        }
    }

    private fun isGeometryEvent(event: WindowEvent): Boolean = when (event) {
        is WindowEvent.Resized, is WindowEvent.ScaleFactorChanged -> true
        is WindowEvent.Surface -> event.event is SurfaceEvent.Resized
        else -> false
    }

    private fun setZOrder(handle: Long) {
        val result = SetWindowPos(
            MemorySegment.ofAddress(hwnd),
            if (handle == HWND_TOP) MemorySegment.NULL else MemorySegment.ofAddress(handle),
            0,
            0,
            0,
            0,
            SWP_NOSIZE or SWP_NOMOVE or SWP_NOACTIVATE or SWP_NOOWNERZORDER,
        )
        if (result == 0) {
            throw IllegalStateException("SetWindowPos(Z-order) failed: ${GetLastError()}")
        }
    }

    private fun enqueue(event: WindowEvent) {
        if (isClosed && !(event is WindowEvent.Surface && event.event == SurfaceEvent.Lost)) return
        when (event) {
            WindowEvent.RedrawRequested -> {
                if (redrawEventQueued) return
                redrawEventQueued = true
            }
            WindowEvent.CloseRequested -> {
                if (closeEventQueued) return
                closeEventQueued = true
            }
            is WindowEvent.Surface -> {
                if (event.event == SurfaceEvent.Lost) {
                    if (lossEventQueued) return
                    lossEventQueued = true
                }
            }
            else -> Unit
        }
        if (started) {
            deliver(this, event)
        } else {
            pendingCreation += event
        }
    }

    private fun enqueueLoss() {
        if (lossEmitted) return
        lossEmitted = true
        closeTextInput()
        isClosed = true
        surfaceHost?.invalidate()
        enqueue(WindowEvent.Surface(SurfaceEvent.Lost))
    }

    /** Closes TSF while the HWND is still valid, including on a native WM_DESTROY path. */
    private fun closeTextInput() {
        val input = textInput ?: return
        textInput = null
        try {
            input.close()
        } catch (error: Throwable) {
            val previous = textCleanupFailure
            textCleanupFailure = if (previous == null) {
                error
            } else {
                previous.addSuppressed(error)
                previous
            }
        }
    }

    private fun scaleFactor(dpi: Int): ScaleFactor {
        require(dpi > 0) { "the Win32 DPI must be positive, was $dpi" }
        return ScaleFactor(dpi.toDouble() / DEFAULT_DPI)
    }

    private fun validateMinimumSize(hwnd: Long, scale: ScaleFactor, style: Int) {
        val minimum = attributes.minSize ?: return
        val scaledWidth = minimum.width * scale.value
        val scaledHeight = minimum.height * scale.value
        require(
            scaledWidth.isFinite() && scaledHeight.isFinite() &&
                scaledWidth > 0.0 && scaledHeight > 0.0 &&
                scaledWidth < Int.MAX_VALUE.toDouble() && scaledHeight < Int.MAX_VALUE.toDouble(),
        ) { "the Win32 minimum size is outside the native range at the creation DPI" }
        val physical = minimum.toPhysical(scale)
        try {
            val outer = Win32WindowProperties.outerSize(hwnd, physical.width, physical.height, style)
            require(outer.width > 0 && outer.height > 0) {
                "the Win32 minimum size is outside the native range at the creation DPI"
            }
        } catch (failure: IllegalStateException) {
            throw IllegalArgumentException(
                "the Win32 minimum size is outside the native range at the creation DPI",
                failure,
            )
        }
    }

    private fun checkedExtent(start: Int, end: Int): Int {
        val extent = end.toLong() - start.toLong()
        check(extent > 0L && extent <= Int.MAX_VALUE.toLong()) {
            "the suggested Win32 rectangle has an invalid extent"
        }
        return extent.toInt()
    }

    internal companion object {
        private const val WM_DESTROY: Int = 0x0002
        private const val WM_MOVE: Int = 0x0003
        private const val WM_SIZE: Int = 0x0005
        private const val WM_PAINT: Int = 0x000F
        private const val WM_GETMINMAXINFO: Int = 0x0024
        private const val WM_WINDOWPOSCHANGED: Int = 0x0047
        private const val WM_DPICHANGED: Int = 0x02E0
        private const val WM_CLOAKED_STATE_CHANGED: Int = 0x03F9
        private const val DEFAULT_DPI: Int = 96
        // Win64 WINDOWPOS: two pointers, four 32-bit geometry values, then flags.
        private const val WINDOWPOS_BYTE_SIZE: Long = 36L
        private const val WINDOWPOS_FLAGS_OFFSET: Long = 32L
        private const val HWND_TOP: Long = 0L
        private const val HWND_BOTTOM: Long = 1L
        private const val SWP_NOSIZE: Int = 0x0001
        private const val SWP_NOMOVE: Int = 0x0002
        private const val SWP_NOACTIVATE: Int = 0x0010
        private const val SWP_SHOWWINDOW: Int = 0x0040
        private const val SWP_HIDEWINDOW: Int = 0x0080
        private const val SWP_NOOWNERZORDER: Int = 0x0200

        fun create(
            id: WindowId,
            attributes: WindowAttributes,
            deliver: (Win32Window, WindowEvent) -> Unit,
            wakeUp: () -> Unit,
            pointerLocks: Win32PointerLockManager,
            textRuntime: Win32TextRuntime?,
            exclusiveServices: Win32ExclusiveServices? = null,
            onSuspendWindowsChanged: () -> Unit = {},
        ): RequestResult<Win32Window> {
            validateAttributes(attributes, exclusiveServices)?.let { error ->
                return RequestResult.Failure(error)
            }
            if (!System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)) {
                return RequestResult.Failure(
                    RequestError.Unsupported("Win32 windows require Windows"),
                )
            }

            val window = Win32Window(
                id = id,
                attributes = attributes,
                ownerThread = Thread.currentThread(),
                deliver = deliver,
                wakeUp = wakeUp,
                pointerLocks = pointerLocks,
                textRuntime = textRuntime,
                exclusiveServices = exclusiveServices,
                onSuspendWindowsChanged = onSuspendWindowsChanged,
            )
            var native: Win32ManagedWindow? = null
            try {
                val created = Win32ManagedWindow.open(attributes.title, window::onNativeMessage)
                native = created
                window.attach(created)
                val fullscreen = attributes.fullscreen
                if (fullscreen != null) {
                    val transition = window.setFullscreen(fullscreen)
                    if (transition is RequestResult.Failure) {
                        val cleanupFailure = runCatching { window.close() }.exceptionOrNull()
                        if (cleanupFailure != null) {
                            return RequestResult.Failure(
                                RequestError.Platform(
                                    0L,
                                    "Win32 fullscreen creation failed: ${transition.error}; " +
                                        "HWND cleanup failed: ${cleanupFailure.message}",
                                ),
                            )
                        }
                        return transition
                    }
                }
                if (window.isClosed) {
                    window.close()
                    return RequestResult.Failure(
                        RequestError.Platform(0L, "the HWND was destroyed during creation"),
                    )
                }
                return RequestResult.Success(window)
            } catch (failure: IllegalArgumentException) {
                val cleanupFailure = runCatching { if (native != null) window.close() }.exceptionOrNull()
                if (cleanupFailure != null) failure.addSuppressed(cleanupFailure)
                return RequestResult.Failure(
                    RequestError.Invalid(failure.message ?: "invalid Win32 window attributes"),
                )
            } catch (failure: IllegalStateException) {
                val cleanupFailure = runCatching { if (native != null) window.close() }.exceptionOrNull()
                if (cleanupFailure != null) failure.addSuppressed(cleanupFailure)
                return RequestResult.Failure(
                    RequestError.Platform(0L, failure.message ?: "Win32 window creation failed"),
                )
            }
        }

        internal fun validateAttributes(
            attributes: WindowAttributes,
            exclusiveServices: Win32ExclusiveServices?,
        ): RequestError? {
            if ('\u0000' in attributes.title) {
                return RequestError.Invalid("the Win32 window title contains NUL")
            }
            if (!attributes.size.width.isFinite() || !attributes.size.height.isFinite() ||
                attributes.size.width <= 0.0 || attributes.size.height <= 0.0
            ) {
                return RequestError.Invalid("the Win32 window size must be finite and positive")
            }
            val minimum = attributes.minSize
            if (minimum != null && (
                    !minimum.width.isFinite() || !minimum.height.isFinite() ||
                        minimum.width <= 0.0 || minimum.height <= 0.0
                    )
            ) {
                return RequestError.Invalid("the Win32 minimum size must be finite and positive")
            }
            if (attributes.fullscreen is FullscreenMode.Exclusive) {
                if (exclusiveServices == null) {
                    return RequestError.Unsupported(
                        "Win32 exclusive fullscreen services are not wired for this window",
                    )
                }
                if (!attributes.visible) {
                    return RequestError.Invalid("exclusive fullscreen requires a visible window")
                }
            }
            if (attributes.appId.isNotEmpty()) {
                return RequestError.Unsupported("Win32 application identity is not implemented")
            }
            if (!attributes.activateOnShow) {
                return RequestError.Unsupported(
                    "Win32 has no show-without-activate policy: activateOnShow=false is not implemented",
                )
            }
            return null
        }
    }
}
