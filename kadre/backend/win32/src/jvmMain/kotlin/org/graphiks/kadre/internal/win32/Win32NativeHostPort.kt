package org.graphiks.kadre.internal.win32

import org.graphiks.kadre.diagnostics.Capability
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreOperation
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.internal.runtime.TextInputCursorCommand
import org.graphiks.kadre.internal.runtime.TextInputDocumentCommand
import org.graphiks.kadre.internal.runtime.TextInputOpenCommand
import org.graphiks.kadre.internal.runtime.TextInputOwner
import org.graphiks.kadre.internal.runtime.TextInputPort

internal enum class Win32PumpMessage { Wake, StopRequest }

internal sealed interface Win32MessageWait {
    data class Message(val id: Int, val wParam: Long, val lParam: Long) : Win32MessageWait
    data object Quit : Win32MessageWait
    data class Error(val lastError: Int) : Win32MessageWait
    data object Idle : Win32MessageWait
}

internal class Win32ControlWindowHandle(val hwnd: Long)

internal interface Win32NativeHostPort : AutoCloseable {
    fun isMainThread(): Boolean
    fun <T> onMainThread(block: () -> T): T
    fun postOnMainThread(block: () -> Unit, onFailure: (Throwable) -> Unit)
    fun deferWindowMutation(block: () -> Unit, onFailure: (Throwable) -> Unit)
    fun stopWorkerCommands()
    fun createControlWindow(messageHandler: (id: Int, wParam: Long, lParam: Long) -> Long): Win32ControlWindowHandle
    fun postWake(hwnd: Long): Boolean
    fun requestStopFromAnyone(hwnd: Long)
    fun waitForMessage(timeoutMillis: Long): Win32MessageWait
    fun translateAndDispatch(wait: Win32MessageWait.Message)
    fun destroyControlWindow(hwnd: Long)

    /** Phase 2: real top-level windows. Messages (WM_CLOSE et al.) reach the handler; wake/stop privates stay pump-owned. */
    fun createTopLevelWindow(
        title: String,
        decorations: Win32WindowDecorations,
        width: Int,
        height: Int,
        messageHandler: (hwnd: Long, id: Int, wParam: Long, lParam: Long) -> Long,
    ): Win32TopLevelWindowHandle

    fun requestCloseWindow(hwnd: Long)
    fun destroyWindow(hwnd: Long)

    /** Native default behavior for unhandled messages (real: DefWindowProcW; fake: 0L). */
    fun defWindowProc(hwnd: Long, message: Int, wParam: Long, lParam: Long): Long

    /** Phase 3 surface: invalidation requests and effective-metrics readback. */
    fun invalidateRect(hwnd: Long)
    fun validateRect(hwnd: Long)
    fun readClientPhysicalSize(hwnd: Long): Pair<Int, Int>
    fun readScaleFactor(hwnd: Long): Double

    /** Copied property snapshots; all layouts and native buffers belong to KFFI. */
    fun readWindow(hwnd: Long): Win32WindowReadback
    fun setWindowTitle(hwnd: Long, title: String)
    fun setWindowStyle(hwnd: Long, style: Int)
    fun setWindowBounds(hwnd: Long, bounds: org.graphiks.kadre.surface.PhysicalRect, frameChanged: Boolean)
    fun outerSizeForClient(hwnd: Long, width: Int, height: Int, style: Int? = null): Pair<Int, Int>
    fun monitorBounds(hwnd: Long): org.graphiks.kadre.surface.PhysicalRect
    fun applyTrackLimits(hwnd: Long, lParam: Long, minimum: org.graphiks.kadre.surface.PhysicalSize?, maximum: org.graphiks.kadre.surface.PhysicalSize?)

    fun setWindowLevel(hwnd: Long, floating: Boolean)
    fun setWindowIcon(hwnd: Long, image: org.graphiks.kadre.surface.BinaryImage?)
    fun setContentProtection(hwnd: Long, enabled: Boolean)
    fun requestAttention(hwnd: Long, attention: org.graphiks.kadre.window.WindowAttention)
    fun beginMoveResize(hwnd: Long, hitTest: Int, clientX: Int, clientY: Int)

    fun showWindow(hwnd: Long)
    fun readKeyboardInput(hwnd: Long, message: Int, wParam: Long, lParam: Long): Win32KeyInput?
    fun trackMouseLeave(hwnd: Long)
    fun cancelMouseLeave(hwnd: Long)
    fun readWheelSettings(): Win32WheelSettings

    val pointerPacketsAvailable: Boolean get() = false
    fun readPointerBatch(pointerId: Int, maxPointers: Int, maxFrames: Int, budget: org.graphiks.kadre.internal.runtime.RuntimePayloadBudget): Win32ContactBatch = error("Pointer packets unavailable")
    fun isPromotedMouseMessage(): Boolean = false
    fun pointerClientPosition(hwnd: Long, x: Int, y: Int): org.graphiks.kadre.surface.LogicalPoint = error("Pointer packets unavailable")
    fun createGesturePort(hwnd: Long, maxPointers: Int, onOutput: (Win32GestureOutput) -> Unit): Win32GesturePort = error("Interaction context unavailable")

    fun createTextInputPort(hwnd: Long): TextInputPort = UnavailableWin32TextInputPort
    fun filterTextKey(hwnd: Long, message: Int, wParam: Long, lParam: Long): Boolean = false
    fun handleTextCharacter(hwnd: Long, message: Int, wParam: Long, lParam: Long): Long? = null
    fun setTextFocus(hwnd: Long, focused: Boolean) {}
    fun closeTextInput(hwnd: Long) {}
}

internal data class Win32WindowReadback(
    val title: String,
    val outerBounds: org.graphiks.kadre.surface.PhysicalRect,
    val clientSize: Pair<Int, Int>,
    val style: Int,
    val scale: Double,
    val minimized: Boolean = false,
    val maximized: Boolean = false,
    val floating: Boolean = false,
    val icon: org.graphiks.kadre.surface.BinaryImage? = null,
    val contentProtection: Boolean = false,
)

/** Port de saisie de texte d'un backend qui ne livre pas ce domaine : `Unsupported`, jamais un faux succès. */
internal object UnavailableWin32TextInputPort : TextInputPort {
    private val failure = KadreFailure.Unsupported(KadreOperation.TextInput)

    override val capability: Capability<Unit> = Capability.Unsupported(failure)

    override fun open(command: TextInputOpenCommand): KadreResult<TextInputOwner> = KadreResult.Failure(failure)

    override suspend fun updateCursor(command: TextInputCursorCommand): KadreResult<Unit> = KadreResult.Failure(failure)

    override suspend fun updateDocument(command: TextInputDocumentCommand): KadreResult<Unit> = KadreResult.Failure(failure)
}
