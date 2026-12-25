package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import org.graphiks.kadre.CursorControl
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
import org.graphiks.kffi.win32.managed.Win32ManagedWindow
import org.graphiks.kffi.win32.managed.Win32WindowProperties

/** An owned HWND and the lifecycle of its NativeSurface.Win32. */
internal class Win32Window private constructor(
    override val id: WindowId,
    private val attributes: WindowAttributes,
    private val ownerThread: Thread,
    private val deliver: (Win32Window, WindowEvent) -> Unit,
    private val wakeUp: () -> Unit,
) : Window {
    private lateinit var native: Win32ManagedWindow
    private var surfaceHost: Win32SurfaceHost? = null
    private val windowChrome = Win32WindowChrome(this, attributes)

    override val surface: SurfaceHost
        get() = checkNotNull(surfaceHost) { "the Win32 surface is not initialized" }

    override val chrome: WindowChrome get() = windowChrome

    override val pointerLock: PointerLock? = null

    override val cursor: CursorControl? = null

    internal val hwnd: Long get() = native.hwnd

    internal var isClosed: Boolean = false
        private set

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
        enqueueLoss()
        native.close()
    }

    internal fun checkOwnerThread() {
        check(Thread.currentThread() === ownerThread) {
            "Win32 windows are confined to their creating thread"
        }
    }

    internal fun setNativeVisible(visible: Boolean) {
        checkOwnerThread()
        native.setVisible(visible)
    }

    internal fun <T> unsupported(message: String): RequestResult<T> =
        if (isClosed) {
            RequestResult.Failure(RequestError.Invalid("the Win32 window is closed"))
        } else {
            RequestResult.Failure(RequestError.Unsupported(message))
        }

    /** Created is queued before every message received while CreateWindowExW was in flight. */
    internal fun start() {
        check(!started) { "the Win32 window has already started" }
        check(!isClosed) { "a destroyed Win32 window cannot start" }
        started = true
        deliver(this, createdEvent())
        val buffered = pendingCreation.toList()
        pendingCreation.clear()
        buffered.forEach { event -> deliver(this, event) }
    }

    internal fun shouldDeliver(event: WindowEvent): Boolean = when (event) {
        WindowEvent.RedrawRequested -> !isClosed && redrawEventQueued
        WindowEvent.CloseRequested -> !isClosed && closeEventQueued
        is WindowEvent.Surface -> {
            if (event.event == SurfaceEvent.Lost) lossEventQueued else !isClosed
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
        val initial = Win32WindowProperties.read(created.hwnd)
        val initialScale = scaleFactor(initial.dpi)
        val requested = attributes.size.toPhysical(initialScale)
        require(requested.width > 0 && requested.height > 0) {
            "the Win32 client size must be positive, was ${requested.width}x${requested.height}"
        }
        val outer = Win32WindowProperties.outerSize(created.hwnd, requested.width, requested.height)
        Win32WindowProperties.setBounds(
            created.hwnd,
            width = outer.width,
            height = outer.height,
            frameChanged = true,
        )

        val snapshot = Win32WindowProperties.read(created.hwnd)
        val hinstance = GetModuleHandleW(MemorySegment.NULL)
        check(hinstance.address() != 0L) { "GetModuleHandleW failed: ${GetLastError()}" }
        surfaceHost = Win32SurfaceHost(
            surface = NativeSurface.Win32(
                hinstance = NativeAddress(hinstance.address()),
                hwnd = NativeAddress(created.hwnd),
            ),
            sizePx = PhysicalSize(snapshot.clientWidth, snapshot.clientHeight),
            scale = scaleFactor(snapshot.dpi),
        )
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

    private fun onNativeMessage(hwnd: Long, message: Int, wParam: Long, lParam: Long): Long =
        when (message) {
            Win32ManagedWindow.WM_CLOSE -> {
                closePosted = false
                enqueue(WindowEvent.CloseRequested)
                0L
            }
            WM_DESTROY -> {
                enqueueLoss()
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            WM_PAINT -> {
                enqueue(WindowEvent.RedrawRequested)
                DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
            }
            else -> DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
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
        isClosed = true
        surfaceHost?.invalidate()
        enqueue(WindowEvent.Surface(SurfaceEvent.Lost))
    }

    private fun scaleFactor(dpi: Int): ScaleFactor = ScaleFactor(dpi.toDouble() / DEFAULT_DPI)

    internal companion object {
        private const val WM_DESTROY: Int = 0x0002
        private const val WM_PAINT: Int = 0x000F
        private const val DEFAULT_DPI: Double = 96.0

        fun create(
            id: WindowId,
            attributes: WindowAttributes,
            deliver: (Win32Window, WindowEvent) -> Unit,
            wakeUp: () -> Unit,
        ): RequestResult<Win32Window> {
            validateAttributes(attributes)?.let { error ->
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
            )
            var native: Win32ManagedWindow? = null
            try {
                val created = Win32ManagedWindow.open(attributes.title, window::onNativeMessage)
                native = created
                window.attach(created)
                if (window.isClosed) {
                    created.close()
                    return RequestResult.Failure(
                        RequestError.Platform(0L, "the HWND was destroyed during creation"),
                    )
                }
                return RequestResult.Success(window)
            } catch (failure: IllegalArgumentException) {
                val cleanupFailure = runCatching { native?.close() }.exceptionOrNull()
                if (cleanupFailure != null) failure.addSuppressed(cleanupFailure)
                return RequestResult.Failure(
                    RequestError.Invalid(failure.message ?: "invalid Win32 window attributes"),
                )
            } catch (failure: IllegalStateException) {
                val cleanupFailure = runCatching { native?.close() }.exceptionOrNull()
                if (cleanupFailure != null) failure.addSuppressed(cleanupFailure)
                return RequestResult.Failure(
                    RequestError.Platform(0L, failure.message ?: "Win32 window creation failed"),
                )
            }
        }

        private fun validateAttributes(attributes: WindowAttributes): RequestError? {
            if ('\u0000' in attributes.title) {
                return RequestError.Invalid("the Win32 window title contains NUL")
            }
            if (attributes.size.width <= 0.0 || attributes.size.height <= 0.0) {
                return RequestError.Invalid("the Win32 window size must be positive")
            }
            if (attributes.minSize != null) {
                return RequestError.Unsupported("Win32 minimum window size is not implemented")
            }
            if (attributes.fullscreen != null) {
                return RequestError.Unsupported("Win32 fullscreen creation is not implemented")
            }
            if (!attributes.resizable) {
                return RequestError.Unsupported("fixed-size Win32 creation is not implemented")
            }
            if (!attributes.decorations) {
                return RequestError.Unsupported("undecorated Win32 creation is not implemented")
            }
            if (attributes.level != WindowLevel.NORMAL) {
                return RequestError.Unsupported("Win32 stacking level creation is not implemented")
            }
            if (attributes.appId.isNotEmpty()) {
                return RequestError.Unsupported("Win32 application identity is not implemented")
            }
            return null
        }
    }
}
