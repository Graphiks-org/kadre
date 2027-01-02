package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.WindowLevel
import org.graphiks.kffi.win32.generated.GetLastError
import org.graphiks.kffi.win32.generated.SetLastError
import org.graphiks.kffi.win32.generated.SetWindowLongPtrW
import org.graphiks.kffi.win32.managed.Win32PlacementValue
import org.graphiks.kffi.win32.managed.Win32WindowOperations
import org.graphiks.kffi.win32.managed.Win32WindowPlacement
import org.graphiks.kffi.win32.managed.Win32WindowProperties
import org.graphiks.kffi.win32.managed.Win32WindowRect

private const val GWL_EXSTYLE: Int = -20

/** Manual borderless transitions over the geometry reconciler owned by Win32Window. */
internal class Win32FullscreenController(
    private val window: Win32Window,
    private val chrome: Win32WindowChrome,
    exclusiveServices: Win32ExclusiveServices? = null,
) {
    private val exclusiveController = exclusiveServices?.let { services ->
        Win32ExclusiveController(
            hwnd = { window.hwnd },
            services = services,
            windowBounds = { Win32WindowProperties.monitorBounds(window.hwnd) },
            visible = { Win32WindowProperties.read(window.hwnd).visible },
            borderlessActive = { isActive },
        )
    }

    private var state: FullscreenState = FullscreenState.WINDOWED
    private var snapshot: FullscreenSnapshot? = null
    private var exclusiveSnapshot: FullscreenSnapshot? = null
    private var uncertifiedExclusiveSnapshot: FullscreenSnapshot? = null
    private var exclusiveFlushPending: Boolean = false

    internal val isActive: Boolean get() = state != FullscreenState.WINDOWED
    internal val isExclusiveControlled: Boolean
        get() = exclusiveFlushPending || exclusiveSnapshot != null ||
            uncertifiedExclusiveSnapshot != null ||
            exclusiveController?.isActive == true || exclusiveController?.isRecovery == true

    /** Drops borderless bookkeeping before the owned HWND is destroyed. */
    internal fun closeBorderless() {
        snapshot = null
        state = FullscreenState.WINDOWED
    }

    /** Terminally closes exclusive owners while the HWND is still alive. */
    internal fun closeExclusive(): List<String> {
        val failures = exclusiveController?.close() ?: emptyList()
        exclusiveSnapshot = null
        uncertifiedExclusiveSnapshot = null
        exclusiveFlushPending = false
        return failures
    }

    internal fun setFullscreen(mode: FullscreenMode?): RequestResult<Unit> {
        if (window.isClosed) {
            return RequestResult.Failure(RequestError.Invalid("the Win32 window is closed"))
        }
        window.checkOwnerThread()
        if (state == FullscreenState.RESTORING) {
            val restored = restore()
            if (restored is RequestResult.Failure) return restored
        }
        return when (mode) {
            null -> when {
                isExclusiveControlled -> restoreExclusive()
                state == FullscreenState.WINDOWED -> RequestResult.Success(Unit)
                else -> restore()
            }
            FullscreenMode.Borderless -> when {
                isExclusiveControlled -> RequestResult.Failure(
                    RequestError.Invalid(EXCLUSIVE_ACTIVE),
                )
                state == FullscreenState.WINDOWED -> enter()
                state == FullscreenState.BORDERLESS -> certifyActive()
                else -> error("fullscreen recovery was not completed")
            }
            is FullscreenMode.Exclusive -> enterExclusive(mode)
        }
    }

    private fun enterExclusive(request: FullscreenMode.Exclusive): RequestResult<Unit> {
        val controller = exclusiveController ?: return RequestResult.Failure(
            RequestError.Unsupported("Win32 exclusive fullscreen services are not wired for this window"),
        )
        if (state != FullscreenState.WINDOWED) {
            return RequestResult.Failure(RequestError.Invalid(BORDERLESS_ACTIVE))
        }
        if (controller.isActive) {
            val result = try {
                controller.enter(request)
            } catch (failure: Exception) {
                resetIdleExclusive(controller)
                return failureResult(failure)
            }
            if (result is RequestResult.Success) {
                try {
                    window.reconcileGeometry()
                } catch (failure: Exception) {
                    return failureResult(failure)
                }
            } else {
                resetIdleExclusive(controller)
            }
            return result
        }
        if (isExclusiveControlled) {
            val visible = try {
                nativeVisible()
            } catch (failure: Exception) {
                return failureResult(failure)
            }
            if (!visible) {
                return RequestResult.Failure(RequestError.Invalid(VISIBLE_REQUIRED))
            }
            val restored = restoreExclusive()
            if (restored is RequestResult.Failure) return restored
        }
        val visible = try {
            nativeVisible()
        } catch (failure: Exception) {
            return failureResult(failure)
        }
        if (!visible) {
            return RequestResult.Failure(RequestError.Invalid(VISIBLE_REQUIRED))
        }
        val saved = try {
            readSnapshot()
        } catch (failure: Exception) {
            return failureResult(failure)
        }
        exclusiveSnapshot = saved
        exclusiveFlushPending = false
        val result = try {
            controller.enter(request)
        } catch (failure: Exception) {
            resetIdleExclusive(controller)
            return failureResult(failure)
        }
        if (result is RequestResult.Success) {
            try {
                window.reconcileGeometry()
            } catch (failure: Exception) {
                return failureResult(failure)
            }
        } else {
            resetIdleExclusive(controller)
        }
        return result
    }

    private fun restoreExclusive(): RequestResult<Unit> {
        val controller = exclusiveController ?: return RequestResult.Success(Unit)
        if (!isExclusiveControlled) return RequestResult.Success(Unit)
        val uncertified = uncertifiedExclusiveSnapshot
        if (uncertified != null) {
            try {
                certifyRestoredNative(uncertified)
            } catch (failure: Exception) {
                return failureResult(failure)
            }
            uncertifiedExclusiveSnapshot = null
            exclusiveSnapshot = uncertified
            exclusiveFlushPending = true
        }
        if (controller.isActive || controller.isRecovery) {
            val result = controller.exit()
            if (result is RequestResult.Failure) {
                if (controller.isActive || controller.isRecovery) return result
                uncertifiedExclusiveSnapshot = exclusiveSnapshot
                exclusiveSnapshot = null
                exclusiveFlushPending = false
                return result
            }
        }
        val saved = exclusiveSnapshot
        if (saved == null) {
            exclusiveFlushPending = false
            return RequestResult.Success(Unit)
        }
        exclusiveFlushPending = true
        return try {
            chrome.applyDeferredChrome(
                originalResizable = saved.resizable,
                originalDecorations = saved.decorations,
                originalLevel = saved.level,
                originalVisible = saved.visible,
            )
            certifyDeferredChrome(saved)
            window.reconcileGeometry()
            exclusiveSnapshot = null
            exclusiveFlushPending = false
            RequestResult.Success(Unit)
        } catch (failure: Exception) {
            failureResult(failure)
        }
    }

    private fun resetIdleExclusive(controller: Win32ExclusiveController) {
        if (controller.isActive || controller.isRecovery) return
        exclusiveSnapshot = null
        uncertifiedExclusiveSnapshot = null
        exclusiveFlushPending = false
    }

    private fun nativeVisible(): Boolean = Win32WindowProperties.read(window.hwnd).visible

    private fun enter(): RequestResult<Unit> {
        val saved = try {
            readSnapshot()
        } catch (failure: Exception) {
            return failureResult(failure)
        }
        snapshot = saved
        state = FullscreenState.BORDERLESS
        return try {
            Win32WindowProperties.setStyle(window.hwnd, saved.borderlessStyle)
            setExtendedStyle(saved.borderlessExtendedStyle)
            Win32WindowProperties.setBounds(
                window.hwnd,
                x = saved.borderlessBounds.x,
                y = saved.borderlessBounds.y,
                width = saved.borderlessBounds.width,
                height = saved.borderlessBounds.height,
                frameChanged = true,
            )
            certifyActiveNative(saved)
            window.reconcileGeometry()
            RequestResult.Success(Unit)
        } catch (failure: Exception) {
            state = FullscreenState.RESTORING
            val recovery = restore()
            if (recovery is RequestResult.Failure) {
                failure.addSuppressed(IllegalStateException(recovery.error.message))
            }
            failureResult(failure)
        }
    }

    private fun restore(): RequestResult<Unit> {
        val saved = snapshot
        if (saved == null) {
            state = FullscreenState.WINDOWED
            return RequestResult.Success(Unit)
        }
        state = FullscreenState.RESTORING
        return try {
            Win32WindowProperties.setStyle(window.hwnd, saved.style)
            setExtendedStyle(saved.extendedStyle)
            Win32WindowPlacement.write(window.hwnd, saved.placement)
            window.applyWindowLevel(saved.level)
            window.setNativeVisible(saved.visible)
            certifyRestoredNative(saved)

            chrome.applyDeferredChrome(
                originalResizable = saved.resizable,
                originalDecorations = saved.decorations,
                originalLevel = saved.level,
                originalVisible = saved.visible,
            )
            certifyDeferredChrome(saved)
            window.reconcileGeometry()
            snapshot = null
            state = FullscreenState.WINDOWED
            RequestResult.Success(Unit)
        } catch (failure: Exception) {
            state = FullscreenState.RESTORING
            RequestResult.Failure(
                RequestError.Platform(
                    0L,
                    failure.message ?: "Win32 borderless restoration failed",
                ),
            )
        }
    }

    private fun certifyActive(): RequestResult<Unit> = try {
        val saved = snapshot ?: throw IllegalStateException("borderless state has no snapshot")
        certifyActiveNative(saved)
        RequestResult.Success(Unit)
    } catch (failure: Exception) {
        failureResult(failure)
    }

    private fun readSnapshot(): FullscreenSnapshot {
        val properties = Win32WindowProperties.read(window.hwnd)
        val monitor = Win32WindowProperties.monitorBounds(window.hwnd)
        return FullscreenSnapshot(
            placement = Win32WindowPlacement.read(window.hwnd),
            style = properties.style,
            extendedStyle = properties.extendedStyle,
            level = chrome.level,
            visible = chrome.visible,
            resizable = chrome.resizable,
            decorations = chrome.decorations,
            clientSize = PhysicalSize(properties.clientWidth, properties.clientHeight),
            monitor = monitor,
            borderlessStyle = win32BorderlessStyle(properties.style),
            borderlessExtendedStyle = win32BorderlessExtendedStyle(properties.extendedStyle),
            borderlessBounds = monitor,
        )
    }

    private fun certifyActiveNative(saved: FullscreenSnapshot) {
        val current = Win32WindowProperties.read(window.hwnd)
        check(current.style == saved.borderlessStyle) {
            "borderless style readback differs: ${current.style} != ${saved.borderlessStyle}"
        }
        check(current.outer == saved.borderlessBounds) {
            "borderless bounds readback differs: ${current.outer} != ${saved.borderlessBounds}"
        }
        check(Win32WindowProperties.monitorBounds(window.hwnd) == saved.monitor) {
            "the borderless window changed monitor"
        }
        check(current.extendedStyle == saved.borderlessExtendedStyle) {
            "borderless extended style readback differs: " +
                "${current.extendedStyle.toUInt().toString(16)} != " +
                saved.borderlessExtendedStyle.toUInt().toString(16)
        }
        check(current.visible == saved.visible) { "borderless visibility changed unexpectedly" }
        checkTopmostIntent(saved.level)
    }

    private fun certifyRestoredNative(saved: FullscreenSnapshot) {
        val placement = Win32WindowPlacement.read(window.hwnd)
        check(placement.normalPosition == saved.placement.normalPosition) {
            "restored placement differs: ${placement.normalPosition} != ${saved.placement.normalPosition}"
        }
        val current = Win32WindowProperties.read(window.hwnd)
        check(current.style == saved.style) { "restored style readback differs" }
        check(current.extendedStyle == saved.extendedStyle) {
            "restored extended style readback differs"
        }
        check(current.visible == saved.visible) { "restored visibility readback differs" }
        check(PhysicalSize(current.clientWidth, current.clientHeight) == saved.clientSize) {
            "restored client size readback differs"
        }
        checkTopmostIntent(saved.level)
    }

    private fun certifyDeferredChrome(saved: FullscreenSnapshot) {
        val current = Win32WindowProperties.read(window.hwnd)
        val expectedStyle = win32WindowStyle(saved.style, chrome.resizable, chrome.decorations)
        check(current.style == expectedStyle) { "deferred chrome style was not applied" }
        check(current.visible == chrome.visible) { "deferred visibility was not applied" }
        check(PhysicalSize(current.clientWidth, current.clientHeight) == saved.clientSize) {
            "deferred chrome changed the restored client size"
        }
        check(current.outer.x == saved.placement.normalPosition.x &&
            current.outer.y == saved.placement.normalPosition.y
        ) { "deferred chrome changed the restored position" }
        checkTopmostIntent(chrome.level)
    }

    private fun checkTopmostIntent(level: WindowLevel) {
        val topmost = Win32WindowOperations.readTopmost(window.hwnd)
        when (level) {
            WindowLevel.ALWAYS_ON_TOP -> check(topmost) { "the window is not topmost" }
            WindowLevel.NORMAL, WindowLevel.ALWAYS_ON_BOTTOM ->
                check(!topmost) { "the window remained topmost" }
        }
    }

    private fun setExtendedStyle(style: Int) {
        SetLastError(0)
        val previous = SetWindowLongPtrW(
            MemorySegment.ofAddress(window.hwnd),
            GWL_EXSTYLE,
            style.toLong() and 0xffffffffL,
        )
        val error = GetLastError()
        check(previous != 0L || error == 0) { "SetWindowLongPtrW(exStyle) failed: $error" }
    }

    private fun failureResult(failure: Exception): RequestResult<Unit> = when (failure) {
        is IllegalArgumentException -> RequestResult.Failure(
            RequestError.Invalid(failure.message ?: "invalid Win32 fullscreen request"),
        )
        else -> RequestResult.Failure(
            RequestError.Platform(0L, failure.message ?: "Win32 fullscreen request failed"),
        )
    }

    private enum class FullscreenState {
        WINDOWED,
        BORDERLESS,
        RESTORING,
    }

    private data class FullscreenSnapshot(
        val placement: Win32PlacementValue,
        val style: Int,
        val extendedStyle: Int,
        val level: WindowLevel,
        val visible: Boolean,
        val resizable: Boolean,
        val decorations: Boolean,
        val clientSize: PhysicalSize,
        val monitor: Win32WindowRect,
        val borderlessStyle: Int,
        val borderlessExtendedStyle: Int,
        val borderlessBounds: Win32WindowRect,
    )
}

private const val BORDERLESS_ACTIVE: String =
    "borderless fullscreen is active; call setFullscreen(null) before requesting exclusive fullscreen"
private const val VISIBLE_REQUIRED: String = "exclusive fullscreen requires a visible window"
private const val EXCLUSIVE_ACTIVE: String =
    "exclusive fullscreen is active or recovering; call setFullscreen(null) before requesting borderless fullscreen"
