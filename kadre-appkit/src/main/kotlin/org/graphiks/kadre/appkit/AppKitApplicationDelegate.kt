@file:OptIn(
    org.graphiks.kffi.CallbackRuntimeApi::class,
    org.graphiks.kffi.objc.PlatformAvailability::class,
)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import org.graphiks.kffi.objc.NSApplication
import org.graphiks.kffi.objc.NSApplicationTerminateReply
import org.graphiks.kffi.objc.managed.ObjCManagedClass
import org.graphiks.kffi.objc.managed.ObjCMethodSignature
import org.graphiks.kffi.objc.managed.ObjCMethodSignatures

/** Prevents AppKit from terminating the host JVM and turns application quit into close requests. */
internal class AppKitApplicationDelegate(
    private val application: NSApplication,
    onTerminate: () -> Unit,
) : AutoCloseable {
    private val instance = applicationDelegateClass.createInstance {
        onULongObject(
            "applicationShouldTerminate:",
            fallback = NSApplicationTerminateReply.NSTerminateCancel.rawValue,
        ) {
            onTerminate()
            NSApplicationTerminateReply.NSTerminateCancel.rawValue
        }
        onBooleanObject("applicationShouldTerminateAfterLastWindowClosed:", fallback = false) {
            false
        }
    }

    init {
        try {
            application.setDelegate(instance.receiver.ptr)
        } catch (error: Throwable) {
            try {
                application.setDelegate(MemorySegment.NULL)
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
            application.setDelegate(MemorySegment.NULL)
        } finally {
            instance.close()
        }
    }
}

private val applicationDelegateClass: ObjCManagedClass by lazy {
    val methods = buildMap<String, ObjCMethodSignature<*>> {
        put("applicationShouldTerminate:", ObjCMethodSignatures.ULongObject)
        put("applicationShouldTerminateAfterLastWindowClosed:", ObjCMethodSignatures.BooleanObject)
    }
    ObjCManagedClass.registerOnce(
        superclassName = "NSObject",
        protocols = setOf("NSApplicationDelegate"),
        methods = methods,
    )
}
