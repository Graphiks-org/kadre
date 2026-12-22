@file:OptIn(
    org.graphiks.kffi.CallbackRuntimeApi::class,
    org.graphiks.kffi.objc.PlatformAvailability::class,
)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import org.graphiks.kffi.objc.NSWindow
import org.graphiks.kffi.objc.managed.ObjCManagedClass
import org.graphiks.kffi.objc.managed.ObjCMethodSignature
import org.graphiks.kffi.objc.managed.ObjCMethodSignatures

/** Window close and key-focus callbacks; the native delegate is assign, so this owner is required. */
internal class AppKitWindowDelegate(
    private val nativeWindow: NSWindow,
    onClose: () -> Unit,
    onFocus: (Boolean) -> Unit,
) : AutoCloseable {
    private val instance = windowDelegateClass.createInstance {
        onBooleanObject("windowShouldClose:", fallback = false) {
            onClose()
            // The contract delivers CloseRequested but keeps the window open until Window.close.
            false
        }
        onVoidObject("windowDidBecomeKey:") { onFocus(true) }
        onVoidObject("windowDidResignKey:") { onFocus(false) }
    }

    init {
        try {
            nativeWindow.setDelegate(instance.receiver.ptr)
        } catch (error: Throwable) {
            try {
                nativeWindow.setDelegate(MemorySegment.NULL)
            } catch (cleanup: Throwable) {
                error.addSuppressed(cleanup)
            }
            try {
                instance.close()
            } catch (cleanup: Throwable) {
                error.addSuppressed(cleanup)
            }
            throw error
        }
    }

    override fun close() {
        try {
            nativeWindow.setDelegate(MemorySegment.NULL)
        } finally {
            instance.close()
        }
    }
}

private val windowDelegateClass: ObjCManagedClass by lazy {
    val methods = buildMap<String, ObjCMethodSignature<*>> {
        put("windowShouldClose:", ObjCMethodSignatures.BooleanObject)
        put("windowDidBecomeKey:", ObjCMethodSignatures.VoidObject)
        put("windowDidResignKey:", ObjCMethodSignatures.VoidObject)
    }
    ObjCManagedClass.registerOnce(
        superclassName = "NSObject",
        protocols = setOf("NSWindowDelegate"),
        methods = methods,
    )
}
