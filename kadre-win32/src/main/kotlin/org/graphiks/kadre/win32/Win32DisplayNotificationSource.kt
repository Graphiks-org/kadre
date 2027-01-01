package org.graphiks.kadre.win32

import java.lang.foreign.MemorySegment
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.graphiks.kffi.win32.generated.DefWindowProcW
import org.graphiks.kffi.win32.managed.Win32DeviceNotificationRegistration
import org.graphiks.kffi.win32.managed.Win32DisplayDeviceEvent
import org.graphiks.kffi.win32.managed.Win32DisplayFlags
import org.graphiks.kffi.win32.managed.Win32DisplayNotification
import org.graphiks.kffi.win32.managed.Win32DisplayNotifications
import org.graphiks.kffi.win32.managed.Win32ManagedWindow
import org.graphiks.kffi.win32.managed.Win32NotificationGuids

/**
 * An owned, never-shown top-level HWND and monitor-interface registration that record display
 * broadcasts for the owner-thread loop. The native callback classifies the message and copies any
 * monitor arrival/removal payload before invoking the detached producer; it never samples displays,
 * retains lParam or calls the application. Callback and payload failures are contained and rethrown
 * on the owner thread instead of crossing the native frontier.
 */
internal class Win32DisplayNotificationSource private constructor(
    private val window: Win32ManagedWindow,
    private val registration: Win32DeviceNotificationRegistration,
    private val closed: AtomicBoolean,
    private val failure: AtomicReference<Throwable?>,
) : AutoCloseable {
    internal val hwnd: Long get() = window.hwnd

    /** Rethrows one recorded producer failure on the event-loop thread. */
    internal fun rethrowFailure() {
        failure.getAndSet(null)?.let { throw it }
    }

    /** Unregisters and closes the owned HWND without generating transitions; idempotent. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            registration.close()
        } finally {
            window.close()
        }
    }

    internal companion object {
        private const val TITLE = "KadreWin32DisplayNotifications"

        fun open(
            onNotification: (Win32DisplayNotification, Win32DisplayDeviceEvent?) -> Unit,
        ): Win32DisplayNotificationSource {
            val closed = AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>(null)
            val window = Win32ManagedWindow.open(TITLE) { hwnd, message, wParam, lParam ->
                if (!closed.get()) {
                    val notification = Win32DisplayNotifications.classify(message, wParam)
                    if (notification != null) {
                        try {
                            val deviceEvent = if (message == Win32DisplayFlags.WM_DEVICECHANGE) {
                                Win32DisplayNotifications.readDeviceEvent(wParam, lParam)
                            } else {
                                null
                            }
                            onNotification(notification, deviceEvent)
                        } catch (error: Throwable) {
                            try {
                                val previous = failure.get()
                                if (previous == null) {
                                    failure.set(error)
                                } else if (previous !== error) {
                                    previous.addSuppressed(error)
                                }
                            } catch (_: Throwable) {
                                // No exception may cross the native window-procedure frontier.
                            }
                        }
                    }
                }
                if (message == Win32ManagedWindow.WM_CLOSE) {
                    0L
                } else {
                    DefWindowProcW(MemorySegment.ofAddress(hwnd), message, wParam, lParam)
                }
            }
            val registration = try {
                Win32DeviceNotificationRegistration.open(
                    window.hwnd,
                    Win32NotificationGuids.DEVINTERFACE_MONITOR,
                )
            } catch (error: Throwable) {
                try {
                    window.close()
                } catch (cleanup: Throwable) {
                    if (cleanup !== error) error.addSuppressed(cleanup)
                }
                throw error
            }
            return Win32DisplayNotificationSource(window, registration, closed, failure)
        }
    }
}
