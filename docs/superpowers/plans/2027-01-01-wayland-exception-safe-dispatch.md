# Wayland Exception-Safe Dispatch Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Move every configure mutation out of native upcalls and make prepared-read cancellation, producer revocation, window destruction, queue clearing and callback unwinding exception-safe.

**Architecture:** Native listeners only append primitive payloads to a per-window raw queue. A configure processor drains that queue on the loop thread through an internal sink, so `ackConfigure`, commits, surface exposure and application-event publication occur after `dispatchPending()`. A display pump wraps every successful `prepareRead()` in `try/finally`; `runBlocking` accumulates the primary failure while cleanup failures become `suppressed`.

**Tech Stack:** Kotlin/JVM 25, Kadre internal ports from PR1, kffi Wayland, kotlin.test/JUnit 5, Docker/sway/`WAYLAND_DEBUG`.

## Global Constraints

- Repository: Kadre; base is PR1 `fix/wayland-close-marshal` after its reviewed squash merge. Rebase with `rebase --onto` before implementation and before opening the PR.
- Branch: `fix/wayland-exception-safe-dispatch`; PR title: `fix(kadre): make Wayland dispatch and unwind exception-safe`.
- Use the existing Kadre robustness worktree. Do not edit kffi in this PR; `WaylandDisplayOps.flush()` remains `Int` until PR4.
- Preserve PR1 close semantics and drain order: `dispatchPending -> close queue -> configure mutations -> tracker.drainBatch -> application callbacks`.
- Listeners copy primitive payloads only. They must not call `ackConfigure`, `commit`, `expose`, `deliver`, chrome setters, proxy close or any other native method.
- Every successful `prepareRead()` has either a completed `readEvents()` call or a `cancelRead()` attempt on every exit, including poll/read/flush/wake/deadline exceptions. `readEvents()` returning `false` counts as completed because kffi clears its prepared flag.
- An observable Kotlin cancel failure makes the connection unusable for another loop. Native `wl_display_cancel_read` returns `void` and kffi exposes no separate errno; document that limit rather than expanding this PR into kffi.
- `runBlocking` stops submissions, revokes input/window/output producers, cancels prepared read, destroys all registered windows, clears native/command queues unconditionally, and attempts `onExit` at most once only if `onStart` completed.
- Preserve the primary exception; attach every cleanup/callback cleanup failure as `suppressed`. Always release the loop’s running state on the owner thread.
- Application delivery may stop at the first callback failure; remaining application events are cleared, not delivered late. No new portable callback or multi-loop guarantee is introduced. Closing the tracker consumes its producers; toolkit/loop reuse is not certified.
- TDD with observed RED/GREEN for each task. Keep adapters internal and run existing Kadre ABI checks without regenerating dumps unless a reviewed public change requires it.
- Draft PR, linear history, Conventional Commits, no auto-merge/direct push to `master`; merge only after explicit approval. Required checks are targeted JVM/ABI tests, all native scenarios including unwind, `PR policy`, `build-and-test` and `wayland-native`.

---

### Task 1: Add a primitive configure queue and loop-thread processor

**Files:**
- Create: `kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessor.kt`
- Create: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessorTest.kt`

**Interfaces:**
- Consumes: PR1 lifecycle/close drain ordering.
- Produces: `RawWindowConfigure`, `WaylandConfigureSink` and `WaylandConfigureProcessor`. PR5 extends this processor with fixed-size and deadline policy.

```kotlin
internal sealed interface RawWindowConfigure {
    data class XdgSerial(val serial: Int) : RawWindowConfigure
    data class ToplevelSize(val width: Int, val height: Int) : RawWindowConfigure
    data class DecorationMode(val mode: WaylandDecorationMode) : RawWindowConfigure
}

internal interface WaylandConfigureSink {
    val sizePx: PhysicalSize
    val scale: ScaleFactor
    fun ackConfigure(serial: Int)
    fun applyConfigure(size: PhysicalSize, scale: ScaleFactor)
    fun commit()
    fun expose(surface: NativeSurface)
    fun deliver(event: WindowEvent)
    fun nativeSurface(): NativeSurface
}
```

- [ ] **Step 1: Write the failing handshake and thread tests**

Define the fake sink in the same test file, then write these tests:

```kotlin
private class FakeSink : WaylandConfigureSink {
    val calls = mutableListOf<String>()
    override var sizePx: PhysicalSize = PhysicalSize(800, 480)
    override val scale: ScaleFactor = ScaleFactor.ONE
    var failureAt: String? = null

    private fun record(category: String, detail: String? = null) {
        if (failureAt == category) throw IllegalStateException(category)
        calls += if (detail == null) category else "$category:$detail"
    }

    override fun ackConfigure(serial: Int) = record("ack", serial.toString())
    override fun applyConfigure(size: PhysicalSize, scale: ScaleFactor) {
        sizePx = size
        record("apply", "${size.width}x${size.height}")
    }
    override fun commit() = record("commit")
    override fun expose(surface: NativeSurface) = record("expose")
    override fun nativeSurface(): NativeSurface =
        NativeSurface.Wayland(NativeAddress(1), NativeAddress(2))

    override fun deliver(event: WindowEvent) {
        when (event) {
            is WindowEvent.Surface -> when (val surface = event.event) {
                is SurfaceEvent.Created ->
                    record("created", "${surface.sizePx.width}x${surface.sizePx.height}")
                is SurfaceEvent.Resized ->
                    record("resized", "${surface.sizePx.width}x${surface.sizePx.height}")
                SurfaceEvent.Lost -> record("lost")
            }
            is WindowEvent.Resized -> record("logical-resized")
            else -> Unit
        }
    }
}
```

```kotlin
@Test
fun enqueueDoesNotMutateAndDrainCompletesBothHandshakeOrders() {
    val sink = FakeSink()
    val processor = WaylandConfigureProcessor(sink, decorationExpected = false, windowId = 7) {}
    processor.enqueue(RawWindowConfigure.ToplevelSize(640, 400))
    processor.enqueue(RawWindowConfigure.XdgSerial(42))
    assertEquals(emptyList(), sink.calls)

    processor.drain()
    assertEquals(
        listOf("ack:42", "apply:640x400", "commit", "expose", "created:640x400"),
        sink.calls,
    )
}

@Test
fun decorationGateWaitsForModeBeforeAck() {
    val sink = FakeSink()
    val processor = WaylandConfigureProcessor(sink, decorationExpected = true, windowId = 7) {}
    processor.enqueue(RawWindowConfigure.ToplevelSize(640, 400))
    processor.enqueue(RawWindowConfigure.XdgSerial(42))
    processor.drain()
    assertEquals(emptyList(), sink.calls)

    processor.enqueue(RawWindowConfigure.DecorationMode(WaylandDecorationMode.ServerSide))
    processor.drain()
    assertEquals("ack:42", sink.calls.first())
}

@Test
fun zeroSizeIsResolvedAtDrainTime() {
    val sink = FakeSink()
    val processor = WaylandConfigureProcessor(sink, decorationExpected = false, windowId = 7) {}
    processor.enqueue(RawWindowConfigure.ToplevelSize(0, 0))
    sink.sizePx = PhysicalSize(1024, 768)
    processor.enqueue(RawWindowConfigure.XdgSerial(9))
    processor.drain()
    assertEquals("apply:1024x768", sink.calls[1])
}

@Test
fun sinkFailureEscapesDrainForRunBlockingAccumulator() {
    val sink = FakeSink().apply { failureAt = "ack" }
    val processor = WaylandConfigureProcessor(sink, decorationExpected = false, windowId = 7) {}
    processor.enqueue(RawWindowConfigure.ToplevelSize(640, 400))
    processor.enqueue(RawWindowConfigure.XdgSerial(42))
    val failure = assertFailsWith<IllegalStateException> { processor.drain() }
    assertEquals("ack", failure.message)
}
```

`FakeSink.calls` records `ack:$serial`, `apply:${width}x${height}`, `commit`, `expose`, `created:${width}x${height}`, `resized:${width}x${height}` and `logical-resized` in that order. `failureAt` throws `IllegalStateException(failureAt)` before recording the selected operation. `sizePx` is mutable only in the fake.

- [ ] **Step 2: Run RED**

Run: `./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandConfigureProcessorTest' --no-daemon --console=plain`

Expected: compilation fails because the raw event, sink and processor types do not exist.

- [ ] **Step 3: Implement the processor**

```kotlin
internal class WaylandConfigureProcessor(
    private val sink: WaylandConfigureSink,
    private val decorationExpected: Boolean,
    private val windowId: Long,
    private val warn: (String) -> Unit,
) {
    private val events = ArrayDeque<RawWindowConfigure>()
    private var pendingSerial = 0
    private var pendingSize: PhysicalSize? = null
    private var observedDecorationMode: WaylandDecorationMode? = null
    private var configured = false
    private var clientSideWarningPrinted = false

    fun enqueue(event: RawWindowConfigure) { events.addLast(event) }
    fun clear() { events.clear(); pendingSerial = 0; pendingSize = null }

    fun drain() {
        while (events.isNotEmpty()) {
            when (val event = events.removeFirst()) {
                is RawWindowConfigure.XdgSerial -> pendingSerial = event.serial
                is RawWindowConfigure.ToplevelSize -> pendingSize = PhysicalSize(
                    width = if (event.width > 0) event.width else sink.sizePx.width,
                    height = if (event.height > 0) event.height else sink.sizePx.height,
                )
                is RawWindowConfigure.DecorationMode -> {
                    observedDecorationMode = event.mode
                    if (event.mode == WaylandDecorationMode.ClientSide && !clientSideWarningPrinted) {
                        clientSideWarningPrinted = true
                        warn("kadre: compositor selected client-side decoration on window $windowId")
                    }
                }
            }
            applyPendingConfigure()
        }
    }

    private fun applyPendingConfigure() {
        val serial = pendingSerial
        if (serial == 0) return
        val requested = pendingSize ?: return
        if (decorationExpected && observedDecorationMode == null) return
        pendingSerial = 0
        pendingSize = null

        sink.ackConfigure(serial)
        val previous = sink.sizePx
        sink.applyConfigure(requested, sink.scale)
        sink.commit()
        if (!configured) {
            configured = true
            val native = sink.nativeSurface()
            sink.expose(native)
            sink.deliver(WindowEvent.Surface(SurfaceEvent.Created(native, requested, sink.scale)))
            return
        }
        if (requested != previous) {
            sink.deliver(WindowEvent.Surface(SurfaceEvent.Resized(requested, sink.scale)))
            sink.deliver(WindowEvent.Resized(requested.toLogical(sink.scale), sink.scale))
        }
    }
}
```

- [ ] **Step 4: Run GREEN and commit**

Run the same targeted command; expected all four tests pass. Then:

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessor.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessorTest.kt
git commit -m "fix(kadre): process Wayland configures outside native upcalls"
```

---

### Task 2: Connect listeners and host drain to the processor

**Files:**
- Modify: `WaylandWindow.kt`, `WaylandHost.kt`, `WaylandEventLoop.kt`, `WaylandEventLoopPorts.kt`
- Modify: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandEventLoopCloseTest.kt`

**Interfaces:**
- Consumes: `WaylandConfigureProcessor` from Task 1 and PR1 `WaylandHostOps`.
- Produces: `WaylandHostOps.drainConfigureCommands()` and `WaylandWindow.drainConfigureEvents()`; `WaylandHostOps.clearQueue()` now also clears every raw configure queue.

- [ ] **Step 1: Replace listener bodies with enqueue-only code**

In `WaylandWindow.install()`, use:

```kotlin
listeners += backend.xdgSurface.addConfigureListener(
    onConfigure = { serial -> configureProcessor.enqueue(RawWindowConfigure.XdgSerial(serial)) },
    onFailure = { failure -> reportListenerFailure("xdg_surface.configure", failure) },
)
listeners += backend.toplevel.addEventsListener(
    onConfigure = { width, height, _ ->
        configureProcessor.enqueue(RawWindowConfigure.ToplevelSize(width, height))
    },
    onClose = { closeRequested = true },
    onFailure = { failure -> reportListenerFailure("xdg_toplevel.configure", failure) },
)
```

The decoration listener similarly enqueues `RawWindowConfigure.DecorationMode(mode)`. Delete `onXdgConfigure`, `onToplevelConfigure`, `onDecorationConfigure` and the old `applyPendingConfigure` from `WaylandWindow`; their state moves to the processor.

- [ ] **Step 2: Implement the production sink inside `WaylandWindow`**

Declare `private var configureProcessor: WaylandConfigureProcessor? = null`. Because decoration is created during `install()`, assign `configureProcessor = WaylandConfigureProcessor(sink, decorationExpected = decoration != null, windowId = id.raw, warn = ::reportDecorationWarning)` at the end of `install()` rather than before decoration creation. Add a private `reportDecorationWarning(message: String)` that prints to `System.err`. The sink delegates as follows:

```kotlin
val sink = object : WaylandConfigureSink {
    override val sizePx: PhysicalSize get() = surfaceHost.sizePx
    override val scale: ScaleFactor get() = surfaceHost.scale
    override fun ackConfigure(serial: Int) = backend.xdgSurface.ackConfigure(serial)
    override fun applyConfigure(size: PhysicalSize, scale: ScaleFactor) =
        surfaceHost.applyConfigure(size, scale)
    override fun commit() = backend.surface.commit()
    override fun expose(surface: NativeSurface) = surfaceHost.expose(surface)
    override fun deliver(event: WindowEvent) =
        this@WaylandWindow.deliver(this@WaylandWindow, event)
    override fun nativeSurface(): NativeSurface = this@WaylandWindow.nativeSurface()
}
```

Add `internal fun drainConfigureEvents()`:

```kotlin
internal fun drainConfigureEvents() {
    val processor = configureProcessor ?: return
    if (isClosed) processor.clear() else processor.drain()
}

internal fun clearConfigureEvents() { configureProcessor?.clear() }
```

`configureProcessor` is nullable until `install()` completes. Creation-failure cleanup calls `clearConfigureEvents()` before proxy destruction.

- [ ] **Step 3: Drain close first, then configures, in host and loop**

Add to `WaylandHostOps`:

```kotlin
fun drainConfigureCommands()
fun stopProducers()
```

Implement in `WaylandHost`:

```kotlin
override fun drainConfigureCommands() {
    for (window in windows) window.drainConfigureEvents()
}

override fun clearQueue() {
    pending.clear()
    windows.forEach(WaylandWindow::clearConfigureEvents)
}
```

Update the PR1 fake host in `WaylandEventLoopCloseTest.kt` with `drainConfigureCommands()` delegating to its fake windows and `stopProducers()` recording the call, so the new interface methods do not leave test compilation broken. In `WaylandEventLoop.pump()`, call `host.drainCloseCommands()` then `host.drainConfigureCommands()` immediately after successful `display.dispatchPending()`, before `tracker.drainBatch()` and `deliverBatch()`. A closed window therefore cannot receive an `ackConfigure` or commit after its destruction.

- [ ] **Step 4: Add an integration test proving listener enqueue has no sink calls**

Extend `WaylandConfigureProcessorTest` with a listener-shaped call: invoke `processor.enqueue` from a thread named `native-upcall`, assert the fake sink thread list is empty, then call `processor.drain()` from a thread named `loop` and assert every sink call records `loop`. Run the targeted test GREEN and commit:

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandWindow.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandHost.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoop.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoopPorts.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessorTest.kt
git commit -m "fix(kadre): drain Wayland configure mutations on loop"
```

---

### Task 3: Make prepared-read cleanup unconditional and exception-safe

**Files:**
- Create: `kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandDisplayPump.kt`
- Modify: `DisplayPoller.kt`, `WaylandEventLoop.kt`
- Create: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandDisplayPumpTest.kt`

**Interfaces:**
- Consumes: PR1 `WaylandDisplayOps` and `PollOutcome`.
- Produces: `WaylandPoller` and `WaylandDisplayPump.awaitEvents(timeoutMillis): PollOutcome`. PR4 changes the poller signature/result and moves flush into this pump.

```kotlin
internal fun interface WaylandPoller {
    fun poll(timeoutMillis: Int): PollOutcome
}
```

- [ ] **Step 1: Write the failing exit-path tests**

Use a fake `WaylandDisplayOps` with mutable handlers for `prepareRead`, `readEvents`, `cancelRead`, and a fake `WaylandPoller` lambda. Write tests for:

```kotlin
@Test
fun pollFailureStillCancelsAndPreservesPrimary() {
    val primary = IllegalStateException("poll")
    val cleanup = IllegalArgumentException("cancel")
    val display = FakeDisplay(cancel = { throw cleanup })
    val pump = WaylandDisplayPump(display, WaylandPoller { throw primary })
    val thrown = assertFailsWith<IllegalStateException> { pump.awaitEvents(0) }
    assertSame(primary, thrown)
    assertEquals(listOf<Throwable>(cleanup), thrown.suppressed.toList())
    assertEquals(1, display.cancelCalls)
}

@Test
fun wakeAndReadExceptionCancelExactlyOnce() {
    val display = FakeDisplay(read = { throw IllegalStateException("read") })
    val pump = WaylandDisplayPump(display, WaylandPoller { PollOutcome.DISPLAY_READY })
    assertFailsWith<IllegalStateException> { pump.awaitEvents(0) }
    assertEquals(1, display.cancelCalls)
}

@Test
fun completedReadDoesNotCancelEvenWhenItReturnsFalse() {
    val display = FakeDisplay(read = { false })
    val pump = WaylandDisplayPump(display, WaylandPoller { PollOutcome.DISPLAY_READY })
    assertEquals(PollOutcome.FAILED, pump.awaitEvents(0))
    assertEquals(0, display.cancelCalls)
}

@Test
fun wakeOutcomeCancels() {
    val display = FakeDisplay()
    val pump = WaylandDisplayPump(display, WaylandPoller { PollOutcome.WAKE_ONLY })
    assertEquals(PollOutcome.WAKE_ONLY, pump.awaitEvents(0))
    assertEquals(1, display.cancelCalls)
}
```

Define the fixture in the same test file:

```kotlin
private class FakeDisplay(
    private val read: () -> Boolean = { true },
    private val cancel: () -> Unit = {},
) : WaylandDisplayOps {
    var cancelCalls = 0
    override val fileDescriptor: Int = 0
    override fun prepareRead(): Int = 0
    override fun readEvents(): Boolean = read()
    override fun cancelRead() { cancelCalls++; cancel() }
    override fun dispatchPending(): Boolean = true
    override fun flush(): Int = 0
    override fun hasError(): Boolean = false
}
```

`prepareRead()` returns `0`; every other method has a deterministic default and call counters. Assert `pump.cancelFailed` after each injected cancel failure and assert it remains `false` after a completed read, including `readEvents == false`.

- [ ] **Step 2: Run RED, implement the pump, then run GREEN**

Run: `./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandDisplayPumpTest' --no-daemon --console=plain`

Expected RED: the pump/poller types are unresolved. Make `DisplayPoller` implement `WaylandPoller` and add:

```kotlin
internal class WaylandDisplayPump(
    private val display: WaylandDisplayOps,
    private val poller: WaylandPoller,
) {
    internal var cancelFailed: Boolean = false
        private set

    fun awaitEvents(timeoutMillis: Int): PollOutcome {
        if (display.prepareRead() != 0) return PollOutcome.INTERRUPTED
        var readCompleted = false
        var primary: Throwable? = null
        try {
            return when (val outcome = poller.poll(timeoutMillis)) {
                PollOutcome.DISPLAY_READY -> {
                    val read = display.readEvents()
                    readCompleted = true
                    if (read) PollOutcome.DISPLAY_READY else PollOutcome.FAILED
                }
                else -> outcome
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (!readCompleted) {
                try { display.cancelRead() } catch (cleanup: Throwable) {
                    cancelFailed = true
                    if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
                }
            }
        }
    }
}
```

Replace `WaylandEventLoop.awaitEvents()` with a `WaylandDisplayPump(display, poller)` property and call `displayPump.awaitEvents(...)`. Keep the existing pre-pump `display.flush()` in this PR; PR4 moves it between prepare and poll.

Run the same targeted command; expected all exit-path tests pass.

- [ ] **Step 3: Commit**

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandDisplayPump.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/DisplayPoller.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoop.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandDisplayPumpTest.kt
git commit -m "fix(kadre): cancel Wayland prepared reads on every exit"
```

---

### Task 4: Rewrite `runBlocking` as an exception accumulator

**Files:**
- Modify: `WaylandEventLoop.kt`, `WaylandHost.kt`, `WaylandEventLoopPorts.kt`, `WaylandOutputTracker.kt`, `WaylandInput.kt`, `WaylandToolkit.kt`
- Create: `kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandConnectionState.kt`
- Create: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandEventLoopUnwindTest.kt`
- Modify: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandOutputTrackerTest.kt`

**Interfaces:**
- Consumes: PR1 `accumulateFailure`, PR1 close sweep, Task 3 display pump.
- Produces: idempotent `WaylandHost.stopProducers()`, a single cleanup path for normal and exceptional exits, and this tracker port so unwind tests can inject close failures:

Declare it in `WaylandEventLoopPorts.kt`:

```kotlin
internal interface WaylandOutputTrackerOps {
    fun installWakeUp(wakeUp: () -> Unit)
    fun drainBatch(): List<DisplayEvent>
    fun close()
}

internal class WaylandConnectionState {
    @Volatile var broken: Boolean = false
        private set
    fun markBroken() { broken = true }
}
```

- [ ] **Step 1: Write the callback/cleanup state-table tests**

Extend the PR1 fake host/display fixture into `WaylandEventLoopUnwindTest.kt`. Each fake method has a call counter and optional injected exception; the fake host records `pendingCleared`, `producersStopped`, `closeSwept`, and the fake tracker records `closeCalls`. Write tests with these exact assertions:

```kotlin
private class RecordingApplication : Application {
    var startFailure: Throwable? = null
    var aboutToWaitFailure: Throwable? = null
    var exitFailure: Throwable? = null
    var onExitCalls = 0

    override fun onStart(host: ApplicationHost) { startFailure?.let { throw it } }
    override fun onAboutToWait(host: ApplicationHost) { aboutToWaitFailure?.let { throw it } }
    override fun onExit(host: ApplicationHost) {
        onExitCalls++
        exitFailure?.let { throw it }
    }
}

@Test
fun onStartFailureSkipsOnExitAndReleasesRunning() {
    val primary = IllegalStateException("start")
    val application = RecordingApplication().apply { startFailure = primary }
    val result = runCatching { loop.runBlocking(application) }
    assertSame(primary, result.exceptionOrNull())
    assertEquals(0, application.onExitCalls)
    assertEquals(1, host.producersStopped)
    assertEquals(1, host.closeSwept)
    assertEquals(1, tracker.closeCalls)
    assertTrue(host.pendingCleared)
    assertFalse(loop.isRunning)
}

@Test
fun callbackFailureAttemptsOnExitOnceAndSuppressesCleanupFailures() {
    val primary = IllegalStateException("callback")
    val cleanup = IllegalArgumentException("destroy")
    val application = RecordingApplication().apply { aboutToWaitFailure = primary }
    host.destroyFailure = cleanup
    host.controlFlow = ControlFlow.Poll
    val result = runCatching { loop.runBlocking(application) }
    assertSame(primary, result.exceptionOrNull())
    assertEquals(1, application.onExitCalls)
    assertEquals(listOf<Throwable>(cleanup), primary.suppressed.toList())
    assertFalse(loop.isRunning)
}

@Test
fun onExitFailureBecomesPrimaryWhenNoEarlierFailureExists() {
    val exitFailure = IllegalStateException("exit")
    val application = RecordingApplication().apply { exitFailure = exitFailure }
    host.exitRequested = true
    val result = runCatching { loop.runBlocking(application) }
    assertSame(exitFailure, result.exceptionOrNull())
    assertEquals(1, application.onExitCalls)
    assertFalse(loop.isRunning)
}

@Test
fun cancelFailureBreaksConnectionOnlyAfterNativeCleanup() {
    val primary = IllegalStateException("callback")
    val cleanup = IllegalArgumentException("cancel")
    val application = RecordingApplication().apply { aboutToWaitFailure = primary }
    host.controlFlow = ControlFlow.Poll
    display.cancelFailure = cleanup
    val result = runCatching { loop.runBlocking(application) }
    assertSame(primary, result.exceptionOrNull())
    assertTrue(connectionState.broken)
    assertEquals(listOf("cancel", "destroy", "tracker-close", "clear", "break"), events)
    assertEquals(listOf<Throwable>(cleanup), primary.suppressed.toList())
}
```

The fake display returns `prepareRead() == -1` and `dispatchPending() == true`, records `cancel`, and exposes `cancelFailure`. The fake host’s `exitRequested` is mutable for these tests. In the callback test, `ControlFlow.Poll` lets the first pump return so `onAboutToWait` throws. In the normal-exit test, `exitRequested = true` skips the pump loop and reaches `onExit` directly. The loop fixture passes `onConnectionBroken = { events += "break"; connectionState.markBroken() }`; fake destroy/tracker/clear methods append `destroy`, `tracker-close` and `clear` to the same `events` list.

- [ ] **Step 2: Run RED**

Run: `./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandEventLoopUnwindTest' --no-daemon --console=plain`

Expected: compilation fails because the new host operations/running accessor and behavior do not exist.

- [ ] **Step 3: Implement producer revocation and the accumulator**

In `WaylandHost` add a private `accepting = true` and:

```kotlin
override fun stopProducers() {
    if (!accepting) return
    accepting = false
    exitRequested = true
    input?.close()
}
```

Include `!accepting` in `createWindow`’s refusal condition and make `enqueue` drop events after producer stop. `clearQueue()` remains the unconditional pending/configure-queue clear from Task 2.

Make `WaylandOutputTracker` implement `WaylandOutputTrackerOps` with `override` on `installWakeUp`, `drainBatch` and `close`. Change the event loop’s primary-constructor tracker property to `WaylandOutputTrackerOps`; keep the production factory’s public-internal `create` parameter typed as concrete `WaylandOutputTracker` and pass it through. Update PR1 test construction to the new property type; the real tracker remains valid, while `WaylandEventLoopUnwindTest` can now use a fake implementing the three methods.

Add `private val onConnectionBroken: () -> Unit` to the event loop’s primary constructor and to its production `create` factory parameters; update every test constructor to pass a recording lambda. In `WaylandToolkit`, add `private val connectionState = WaylandConnectionState()`, include `check(!connectionState.broken) { "the Wayland connection is unusable" }` in `createEventLoop`, and pass this callback to the factory:

```kotlin
{
    connectionState.markBroken()
    client.close()
}
```

The callback runs only after window/tracker cleanup, so native destruction still has a live connection. The guard is only for a broken connection, not a new general single-loop policy.

Replace `runBlocking()` with:

```kotlin
override fun runBlocking(application: Application) {
    check(!closed) { "this event loop has been closed" }
    check(!running) { "this event loop is already running" }
    running = true
    var started = false
    var failure: Throwable? = null
    try {
        try {
            host.install()
            application.onStart(host)
            started = true
            while (!host.exitRequested) {
                pump(application)
                if (host.exitRequested) break
                application.onAboutToWait(host)
            }
        } catch (thrown: Throwable) {
            failure = thrown
        }

        var connectionBroken = displayPump.cancelFailed
        try { host.stopProducers() } catch (cleanup: Throwable) {
            failure = accumulateFailure(failure, cleanup)
        }
        try { display.cancelRead() } catch (cleanup: Throwable) {
            connectionBroken = true
            failure = accumulateFailure(failure, cleanup)
        }
        try { host.cutOffAndDestroyWindows() } catch (cleanup: Throwable) {
            failure = accumulateFailure(failure, cleanup)
        }
        try { tracker.close() } catch (cleanup: Throwable) {
            failure = accumulateFailure(failure, cleanup)
        }
        try { host.clearQueue() } catch (cleanup: Throwable) {
            failure = accumulateFailure(failure, cleanup)
        }
        if (connectionBroken) {
            try { onConnectionBroken() } catch (cleanup: Throwable) {
                failure = accumulateFailure(failure, cleanup)
            }
        }
        if (started) {
            try { application.onExit(host) } catch (cleanup: Throwable) {
                failure = accumulateFailure(failure, cleanup)
            }
        }
    } finally {
        running = false
    }
    if (failure != null) throw failure
}

internal val isRunning: Boolean get() = running
```

Add `private var running = false` backing the internal read-only `isRunning` property. The outer `finally` releases it on every path. Every cleanup step is attempted even after a failure; no new roundtrip or application-event delivery is started during cleanup. `tracker.close()` is idempotent and revokes output producers; `WaylandToolkit.close()` remains safe as the later owner cleanup.

Do not call `dispatchPending()` a second time during cleanup. kffi isolates listener exceptions, configure mutations run after native dispatch, and application exceptions occur after dispatch; if `dispatchPending()` itself throws, the connection is treated as unusable and cleanup proceeds without another native roundtrip.

Harden the two producer cleanups so one observable failure cannot skip the remaining revocations or queue clears. Replace `WaylandOutputTracker.close()` with:

```kotlin
internal fun close() {
    val failures = mutableListOf<Throwable>()
    fun attempt(step: () -> Unit) {
        try { step() } catch (failure: Throwable) { failures += failure }
    }
    attempt { registryListener?.revoke() }
    registryListener = null
    for (entry in entries.values) {
        attempt { entry.listener?.revoke() }
        attempt { entry.output.close() }
    }
    entries.clear()
    queue.clear()
    throwCombinedFailures(failures)
}
```

Replace `WaylandInput.close()`’s listener loop with `WaylandWindowCleanup(listeners.map { listener -> { listener.revoke() } }).destroy()` inside `try`, and put `listeners.clear()`, `pendingKeys.clear()`, `pressed.clear()`, `scroll.clear()` and `pointerWindow = null` in `finally`; keep `closed = true` before cleanup. Add a `WaylandOutputTrackerTest` case whose fake `BoundOutput.close()` throws: assert the first exception is preserved, a second injected failure is suppressed, and a subsequent `drainBatch()` is empty because the raw queue was cleared.

- [ ] **Step 4: Run GREEN and the full portable suite**

```bash
./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandEventLoopUnwindTest' \
  --tests 'org.graphiks.kadre.wayland.WaylandOutputTrackerTest' \
  --no-daemon --console=plain --stacktrace
./gradlew :kadre:jvmTest :kadre-wayland:test :kadre:checkKotlinAbi \
  :kadre-wayland:checkKotlinAbi --no-daemon --console=plain --stacktrace
```

Expected: state-table tests and all existing portable/ABI checks pass.

- [ ] **Step 5: Commit**

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoop.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandHost.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoopPorts.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandOutputTracker.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandInput.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandToolkit.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandConnectionState.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandEventLoopUnwindTest.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandOutputTrackerTest.kt
git commit -m "fix(kadre): make Wayland runBlocking unwind exception-safe"
```

---

### Task 5: Add the bounded sway unwind scenario and verify the stack

**Files:**
- Modify: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandCloseDriver.kt`
- Modify: `docker/wayland-preview/run-native-suite.sh`

**Interfaces:**
- Consumes: the PR1 wire-scenario helper and Task 4 accumulator.
- Produces: an `unwind` scenario proving primary propagation, one `onExit`, destruction before `onExit`, and no late callback/wedge.

- [ ] **Step 1: Add the `unwind` driver scenario**

Extend `WaylandCloseDriver.main(args)` with `unwind`. The application creates one `decorations = false` window. On first `SurfaceEvent.Created`, it prints `PHASE created` and throws a dedicated `UnwindProbe` instance. `onExit()` prints `PHASE onExit` and increments its counter; every other application callback increments a late-callback counter after the probe. `main` catches the throwable, requires it to be the same `UnwindProbe` instance, requires `onExit == 1` and `lateCallbacks == 0`, closes loop/toolkit in `finally`, retains the 10-second watchdog, and prints `RESULT ok` only when all assertions hold.

- [ ] **Step 2: Register the scenario with wire evidence**

Call:

```bash
run_wire_scenario unwind org.graphiks.kadre.wayland.WaylandCloseDriverKt unwind
```

After it returns, assert that `xdg_toplevel`, `xdg_surface` and `wl_surface` destroy lines exist in that order and precede `PHASE onExit`. Update script comments/counts from thirteen to fourteen scenarios and from ten to eleven main-container scenarios, including the final success message.

- [ ] **Step 3: Run all portable and native verification**

```bash
./gradlew :kadre:jvmTest :kadre-wayland:test :kadre:checkKotlinAbi \
  :kadre-wayland:checkKotlinAbi --no-daemon --console=plain --stacktrace
./gradlew :kadre-wayland:waylandConformanceDist --no-daemon --console=plain --stacktrace
docker build -t kadre-wayland-preview-unwind docker/wayland-preview
bash docker/wayland-preview/run-native-suite.sh \
  "$PWD/kadre-wayland/build/wayland-conformance" \
  kadre-wayland-preview-unwind "$PWD/build/wayland-native-logs"
```

Expected: all fourteen scenarios pass; unwind exits before its timeout with the expected primary and wire order. If native execution is unavailable locally, record it and use CI evidence only.

- [ ] **Step 4: Commit and open the stacked draft PR**

```bash
git add kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandCloseDriver.kt \
  docker/wayland-preview/run-native-suite.sh
git commit -m "test(kadre): prove Wayland unwind on sway"
```

Rebase onto the newly merged PR1 `master` with `rebase --onto`, retarget the PR to `master`, and verify again. Open a draft PR titled `fix(kadre): make Wayland dispatch and unwind exception-safe` with the required template and explicit changelog decision. Document the native cancel-errno and managed-destructor limitations. Wait for all required checks and explicit tranche approval; do not enable auto-merge.
