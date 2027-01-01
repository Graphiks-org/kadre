@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlin.system.exitProcess
import org.graphiks.kffi.objc.CAMetalLayer
import org.graphiks.kffi.objc.ObjCRuntime
import org.graphiks.kffi.objc.ObjCRuntime.autoreleasePool
import org.graphiks.kffi.objc.managed.release
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId

private const val CREATED_TURN_LIMIT: Int = 240
private const val ACQUISITION_TIMEOUT_NANOS: Long = 2_000_000_000L
private const val PRESENTATION_TIMEOUT_NANOS: Long = 5_000_000_000L
private const val POLL_INTERVAL_NANOS: Long = 10_000_000L

private var failures: Int = 0
private var failed: Boolean = false

private fun verify(label: String, ok: Boolean, detail: String = "") {
    if (!ok) {
        failures += 1
        failed = true
    }
    val status = if (ok) "PASS" else "FAIL"
    val suffix = if (detail.isEmpty()) "" else "  [$detail]"
    println("$status  $label$suffix")
}

fun main() {
    println("thread=${Thread.currentThread().name}")
    val driver = MetalSmokeDriver()
    val loop = AppKitToolkit().createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(driver)
    } catch (error: Throwable) {
        verify("runBlocking completes without throwing", false, error.stackTraceToString())
    } finally {
        try {
            loop.close()
        } catch (error: Throwable) {
            verify("loop.close completes without throwing", false, error.stackTraceToString())
        }
    }

    verify("a SurfaceEvent.Created arrived", driver.created != null)
    verify("device initialization completed", driver.deviceInitialized)
    verify("acquisition and joint presentation completed", driver.presentationObserved)
    verify("command queue cleanup completed", driver.queueCleanupCompleted)
    verify("command queue released exactly once", driver.queueReleased)
    verify("onExit ran", driver.exitRan)
    val expectedLosses = if (driver.windowCreationSucceeded) 1 else 0
    verify(
        "cleanup delivers the expected SurfaceEvent.Lost count",
        driver.cleanupLostCount == expectedLosses,
        "expected=$expectedLosses actual=${driver.cleanupLostCount}",
    )

    val resultOk = failures == 0 &&
        driver.created != null &&
        driver.deviceInitialized &&
        driver.presentationObserved &&
        driver.queueCleanupCompleted &&
        driver.queueReleased &&
        driver.exitRan &&
        driver.cleanupLostCount == expectedLosses
    if (!resultOk && failures == 0) {
        verify("all required RESULT gates pass", false, "one or more required flags are false")
    }
    println(if (resultOk) "RESULT ok" else "RESULT $failures failure(s)")
    exitProcess(if (resultOk) 0 else 1)
}

private class MetalSmokeDriver : Application {
    var created: SurfaceEvent.Created? = null
        private set

    var deviceInitialized: Boolean = false
        private set

    var presentationObserved: Boolean = false
        private set

    var queueCleanupCompleted: Boolean = false
        private set

    var queueReleased: Boolean = false
        private set

    var exitRan: Boolean = false
        private set

    var cleanupLostCount: Int = 0
        private set

    var windowCreationSucceeded: Boolean = false
        private set

    private var window: Window? = null
    private var frames: Int = 0
    private var smokeAttempted: Boolean = false
    private var closeInitiated: Boolean = false
    private var finishRequested: Boolean = false
    private var commitCalled: Boolean = false

    override fun onStart(host: ApplicationHost) {
        host.controlFlow = ControlFlow.Poll
        val result = host.createWindow(
            WindowAttributes(
                title = "kadre metal smoke",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                activateOnShow = true,
            ),
        )
        val createdWindow = result.getOrNull()
        verify("createWindow returns Success", createdWindow != null, result.toString())
        if (createdWindow == null) {
            requestExit(host)
            return
        }
        window = createdWindow
        windowCreationSucceeded = true
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        if (window != this.window?.id) return
        if (event == WindowEvent.CloseRequested) {
            // The driver owns teardown. The contract keeps the window open until Window.close().
            return
        }
        val surfaceEvent = (event as? WindowEvent.Surface)?.event ?: return
        when (surfaceEvent) {
            is SurfaceEvent.Created -> created = surfaceEvent
            SurfaceEvent.Lost -> {
                if (closeInitiated) {
                    cleanupLostCount += 1
                } else {
                    verify("no SurfaceEvent.Lost arrives before closeInitiated", false)
                }
            }
            is SurfaceEvent.Resized -> Unit
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        if (finishRequested) return
        frames += 1
        try {
            if (failed) return
            val createdEvent = created
            if (createdEvent == null) {
                if (frames > CREATED_TURN_LIMIT) {
                    verify(
                        "SurfaceEvent.Created arrives within 240 Poll turns",
                        false,
                        "frames=$frames",
                    )
                }
                return
            }
            if (smokeAttempted) return
            smokeAttempted = true
            autoreleasePool {
                runMetalSmoke(createdEvent)
            }
        } catch (error: Throwable) {
            verify(
                "Metal acquisition and command-buffer presentation do not throw",
                false,
                error.stackTraceToString(),
            )
        } finally {
            if (failed || smokeAttempted || frames > CREATED_TURN_LIMIT) {
                requestExit(host)
            }
        }
    }

    override fun onExit(host: ApplicationHost) {
        exitRan = true
    }

    private fun requestExit(host: ApplicationHost) {
        if (finishRequested) return
        finishRequested = true
        closeInitiated = true
        host.exit()
    }

    /** Runs inside the single outer pool opened by onAboutToWait. */
    private fun runMetalSmoke(createdEvent: SurfaceEvent.Created) {
        val surface = createdEvent.surface
        verify(
            "the created surface is a MetalLayer",
            surface is NativeSurface.MetalLayer,
            surface::class.simpleName ?: "null",
        )
        if (surface !is NativeSurface.MetalLayer) return

        val layerAddress = surface.layer.raw
        verify("the MetalLayer handle is non-zero", layerAddress != 0L, layerAddress.toString())
        if (layerAddress == 0L) return

        val layer = CAMetalLayer(MemorySegment.ofAddress(layerAddress))
        val device = layer.preferredDevice()
        verify(
            "preferredDevice returns a non-NULL Metal device",
            device != MemorySegment.NULL,
            "device=${device.address()} layer=$layerAddress; macOS 10.15+ is required",
        )
        if (device == MemorySegment.NULL) return

        layer.setDevice(device)
        deviceInitialized = true
        println("MEASURE preferredDevice=${device.address()} layer=$layerAddress")

        val drawable = acquireDrawable(layer)
        if (drawable == MemorySegment.NULL) return

        val texture = ObjCRuntime.msgSend(
            ValueLayout.ADDRESS,
            drawable,
            ObjCRuntime.sel("texture"),
        ) as MemorySegment
        verify(
            "the drawable texture is non-NULL",
            texture != MemorySegment.NULL,
            "texture=${texture.address()}",
        )
        if (texture == MemorySegment.NULL) return

        val drawableId = ObjCRuntime.msgSend(
            ValueLayout.JAVA_LONG,
            drawable,
            ObjCRuntime.sel("drawableID"),
        ) as Long
        println("MEASURE drawableID=$drawableId")

        presentViaCommandBuffer(device, drawable, texture)
    }

    /** Every call and retry remains in the caller's outer autorelease pool. */
    private fun acquireDrawable(layer: CAMetalLayer): MemorySegment {
        var attempts = 0
        val start = System.nanoTime()
        while (true) {
            val candidate = layer.nextDrawable()
            attempts += 1
            val elapsed = System.nanoTime() - start
            if (candidate != MemorySegment.NULL && elapsed < ACQUISITION_TIMEOUT_NANOS) {
                verify(
                    "nextDrawable returns non-NULL strictly before the 2 s deadline",
                    true,
                    "attempts=$attempts elapsedMillis=${elapsed / 1_000_000.0}",
                )
                return candidate
            }
            if (elapsed >= ACQUISITION_TIMEOUT_NANOS) {
                verify(
                    "nextDrawable returns non-NULL strictly before the 2 s deadline",
                    false,
                    "attempts=$attempts lateNonNull=${candidate != MemorySegment.NULL} " +
                        "elapsedMillis=${elapsed / 1_000_000.0}",
                )
                return MemorySegment.NULL
            }
            turnRunLoopAndSleep(start, ACQUISITION_TIMEOUT_NANOS)
            if (System.nanoTime() - start >= ACQUISITION_TIMEOUT_NANOS) {
                verify(
                    "nextDrawable returns non-NULL strictly before the 2 s deadline",
                    false,
                    "attempts=$attempts deadline reached before the next call",
                )
                return MemorySegment.NULL
            }
        }
    }

    /** The only queue release is in cleanupQueue, called by the single finally below. */
    private fun presentViaCommandBuffer(
        device: MemorySegment,
        drawable: MemorySegment,
        texture: MemorySegment,
    ) {
        var commandBuffer = MemorySegment.NULL
        var queue = MemorySegment.NULL
        commitCalled = false
        try {
            queue = ObjCRuntime.msgSend(
                ValueLayout.ADDRESS,
                device,
                ObjCRuntime.sel("newCommandQueue"),
            ) as MemorySegment
            verify(
                "newCommandQueue returns a non-NULL queue",
                queue != MemorySegment.NULL,
                "queue=${queue.address()}",
            )
            if (queue == MemorySegment.NULL) return

            commandBuffer = ObjCRuntime.msgSend(
                ValueLayout.ADDRESS,
                queue,
                ObjCRuntime.sel("commandBuffer"),
            ) as MemorySegment
            verify(
                "commandBuffer returns a non-NULL command buffer",
                commandBuffer != MemorySegment.NULL,
                "commandBuffer=${commandBuffer.address()}",
            )
            if (commandBuffer == MemorySegment.NULL) return

            val descriptorClass = ObjCRuntime.getClass("MTLRenderPassDescriptor")
            verify(
                "MTLRenderPassDescriptor class is non-NULL",
                descriptorClass != MemorySegment.NULL,
                "class=${descriptorClass.address()}",
            )
            if (descriptorClass == MemorySegment.NULL) return

            val descriptor = ObjCRuntime.msgSend(
                ValueLayout.ADDRESS,
                descriptorClass,
                ObjCRuntime.sel("renderPassDescriptor"),
            ) as MemorySegment
            verify(
                "renderPassDescriptor returns a non-NULL descriptor",
                descriptor != MemorySegment.NULL,
                "descriptor=${descriptor.address()}",
            )
            if (descriptor == MemorySegment.NULL) return

            val attachments = ObjCRuntime.msgSend(
                ValueLayout.ADDRESS,
                descriptor,
                ObjCRuntime.sel("colorAttachments"),
            ) as MemorySegment
            verify(
                "colorAttachments returns a non-NULL attachment array",
                attachments != MemorySegment.NULL,
                "attachments=${attachments.address()}",
            )
            if (attachments == MemorySegment.NULL) return

            val attachment = ObjCRuntime.msgSend(
                ValueLayout.ADDRESS,
                attachments,
                ObjCRuntime.sel("objectAtIndexedSubscript:"),
                0L,
            ) as MemorySegment
            verify(
                "objectAtIndexedSubscript(0) returns a non-NULL attachment",
                attachment != MemorySegment.NULL,
                "attachment=${attachment.address()}",
            )
            if (attachment == MemorySegment.NULL) return

            ObjCRuntime.msgSend(
                null,
                attachment,
                ObjCRuntime.sel("setTexture:"),
                texture,
            )
            // MTLLoadActionClear = 2 and MTLStoreActionStore = 1.
            ObjCRuntime.msgSend(
                null,
                attachment,
                ObjCRuntime.sel("setLoadAction:"),
                2L,
            )
            ObjCRuntime.msgSend(
                null,
                attachment,
                ObjCRuntime.sel("setStoreAction:"),
                1L,
            )

            val encoder = ObjCRuntime.msgSend(
                ValueLayout.ADDRESS,
                commandBuffer,
                ObjCRuntime.sel("renderCommandEncoderWithDescriptor:"),
                descriptor,
            ) as MemorySegment
            verify(
                "renderCommandEncoderWithDescriptor returns a non-NULL encoder",
                encoder != MemorySegment.NULL,
                "encoder=${encoder.address()}",
            )
            if (encoder == MemorySegment.NULL) return

            ObjCRuntime.msgSend(null, encoder, ObjCRuntime.sel("endEncoding"))

            val presentationStart = System.nanoTime()
            ObjCRuntime.msgSend(
                null,
                commandBuffer,
                ObjCRuntime.sel("presentDrawable:"),
                drawable,
            )
            commitCalled = true
            ObjCRuntime.msgSend(null, commandBuffer, ObjCRuntime.sel("commit"))
            pollPresentation(drawable, commandBuffer, presentationStart)
        } catch (error: Throwable) {
            verify(
                "command-buffer phase completes without throwing",
                false,
                error.stackTraceToString(),
            )
        } finally {
            cleanupQueue(queue, commandBuffer, drawable)
        }
    }

    /** Success requires both values in one poll strictly before the deadline; equality fails. */
    private fun pollPresentation(
        drawable: MemorySegment,
        commandBuffer: MemorySegment,
        presentationStart: Long,
    ) {
        val successLabel =
            "joint presentedTime+Completed observation succeeds strictly before the 5 s deadline"
        var attempts = 0
        while (true) {
            attempts += 1
            val presentedTime = ObjCRuntime.msgSend(
                ValueLayout.JAVA_DOUBLE,
                drawable,
                ObjCRuntime.sel("presentedTime"),
            ) as Double
            val status = readCommandBufferStatus(commandBuffer)
            val elapsed = System.nanoTime() - presentationStart
            println(
                "MEASURE presentationPoll attempt=$attempts presentedTime=$presentedTime " +
                    "status=$status elapsedMillis=${elapsed / 1_000_000.0}",
            )

            if (status == 5L) {
                verify(
                    "commandBuffer status Error (5) fails immediately",
                    false,
                    "presentedTime=$presentedTime attempts=$attempts " +
                        "elapsedMillis=${elapsed / 1_000_000.0}",
                )
                return
            }
            if (presentedTime != 0.0 && status == 4L && elapsed < PRESENTATION_TIMEOUT_NANOS) {
                verify(
                    successLabel,
                    true,
                    "presentedTime=$presentedTime status=$status attempts=$attempts " +
                        "elapsedMillis=${elapsed / 1_000_000.0}",
                )
                presentationObserved = true
                return
            }
            if (elapsed >= PRESENTATION_TIMEOUT_NANOS) {
                verify(
                    successLabel,
                    false,
                    "presentedTime=$presentedTime status=$status attempts=$attempts " +
                        "elapsedMillis=${elapsed / 1_000_000.0}; deadline equality fails",
                )
                return
            }

            turnRunLoopAndSleep(presentationStart, PRESENTATION_TIMEOUT_NANOS)
            if (System.nanoTime() - presentationStart >= PRESENTATION_TIMEOUT_NANOS) {
                verify(
                    successLabel,
                    false,
                    "presentedTime=$presentedTime status=$status attempts=$attempts " +
                        "deadline reached before the next poll",
                )
                return
            }
        }
    }

    /** Dispatches every post-creation exit and contains the only queue release call. */
    private fun cleanupQueue(
        queue: MemorySegment,
        commandBuffer: MemorySegment,
        drawable: MemorySegment,
    ) {
        if (queueReleased) {
            println("MEASURE command queue cleanup found queueReleased=true")
            return
        }
        if (queue == MemorySegment.NULL) return

        if (!commitCalled) {
            println("MEASURE command queue cleanup path=pre-commit")
        } else {
            if (commandBuffer == MemorySegment.NULL) {
                verify("committed commandBuffer remains available for cleanup", false)
                println("MEASURE cleanup uncertain; exit=1 release=false teardown=false")
                exitProcess(1)
            }

            var decisiveStatus: Long? = try {
                readCommandBufferStatus(commandBuffer)
            } catch (error: Throwable) {
                verify(
                    "cleanup initial commandBuffer status read completes",
                    false,
                    error.stackTraceToString(),
                )
                null
            }
            println("MEASURE cleanup initialStatus=$decisiveStatus")

            if (!isTerminalStatus(decisiveStatus)) {
                try {
                    ObjCRuntime.msgSend(
                        null,
                        commandBuffer,
                        ObjCRuntime.sel("waitUntilCompleted"),
                    )
                } catch (error: Throwable) {
                    verify(
                        "cleanup waitUntilCompleted completes",
                        false,
                        error.stackTraceToString(),
                    )
                    println("MEASURE cleanup uncertain; exit=1 release=false teardown=false")
                    exitProcess(1)
                }

                decisiveStatus = try {
                    readCommandBufferStatus(commandBuffer)
                } catch (error: Throwable) {
                    verify(
                        "cleanup post-wait commandBuffer status read completes",
                        false,
                        error.stackTraceToString(),
                    )
                    println("MEASURE cleanup uncertain; exit=1 release=false teardown=false")
                    exitProcess(1)
                }
                if (!isTerminalStatus(decisiveStatus)) {
                    verify(
                        "cleanup commandBuffer status is terminal after wait",
                        false,
                        "status=$decisiveStatus",
                    )
                    println("MEASURE cleanup uncertain; exit=1 release=false teardown=false")
                    exitProcess(1)
                }
            }

            try {
                val cleanupPresentedTime = ObjCRuntime.msgSend(
                    ValueLayout.JAVA_DOUBLE,
                    drawable,
                    ObjCRuntime.sel("presentedTime"),
                ) as Double
                if (cleanupPresentedTime != 0.0 && !presentationObserved) {
                    println(
                        "MEASURE late presentedTime=$cleanupPresentedTime during cleanup; logOnly=true",
                    )
                } else {
                    println("MEASURE cleanup presentedTime=$cleanupPresentedTime logOnly=true")
                }
            } catch (error: Throwable) {
                verify(
                    "cleanup presentedTime diagnostic read completes",
                    false,
                    error.stackTraceToString(),
                )
            }
            println("MEASURE command queue cleanup path=post-commit status=$decisiveStatus")
        }

        try {
            ObjCRuntime.release(queue)
        } catch (error: Throwable) {
            verify(
                "command queue release completes without throwing",
                false,
                error.stackTraceToString(),
            )
            println("MEASURE command queue release exception recorded; retry=false")
            return
        }
        queueReleased = true
        queueCleanupCompleted = true
        verify("command queue release completes without throwing", true)
    }

    private fun readCommandBufferStatus(commandBuffer: MemorySegment): Long =
        ObjCRuntime.msgSend(
            ValueLayout.JAVA_LONG,
            commandBuffer,
            ObjCRuntime.sel("status"),
        ) as Long
}

private fun isTerminalStatus(status: Long?): Boolean = status == 4L || status == 5L

/** Uses a nested run-loop pool; the caller's outer pool remains open across this call. */
private fun turnRunLoopAndSleep(startNanos: Long, timeoutNanos: Long) {
    AppKitRuntime.turnRunLoop()
    val remaining = timeoutNanos - (System.nanoTime() - startNanos)
    if (remaining <= 0L) return
    val sleepNanos = minOf(POLL_INTERVAL_NANOS, remaining)
    Thread.sleep(sleepNanos / 1_000_000L, (sleepNanos % 1_000_000L).toInt())
}
