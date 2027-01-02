# Wayland Close Marshal Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make Wayland `Window.close()` callable from any thread, immediately invalidate the logical window/surface, and destroy each native proxy exactly once on the event-loop thread.

**Architecture:** An atomic per-window lifecycle is linearized inside a loop-owned MPSC close queue. Public `close()` only transitions `OPEN -> CLOSE_QUEUED`, invalidates the surface handle, enqueues one command and signals the loop. The loop drains commands in the incremental order `dispatchPending` (with `isClosed`-guarded configure upcalls) -> close queue -> `tracker.drainBatch` -> application callbacks; PR2 owns the separate post-close configure-mutation drain and the full five-phase order. Teardown cuts off submissions and sweeps every registered window through the same destruction path.

**Tech Stack:** Kotlin/JVM 25, `AtomicReference`, `ConcurrentLinkedQueue`, Kadre internal ports, kffi Wayland/Posix, kotlin.test/JUnit 5, Docker/sway/`WAYLAND_DEBUG`.

## Global Constraints

- Repository: Kadre; base `516149432fe69d02fefb9b5253cd5df5ac71c0a4` plus the approved spec commit `769e0df67382f2735441093b872d228019e96f86`.
- Branch: `fix/wayland-close-marshal`; PR title: `fix(kadre): marshal Wayland window close onto event loop`.
- Use the existing worktree `/Users/chaos/workspace/kadre-dig/worktrees/kadre-wayland-robustness`; do not edit the outer Winit checkout or the main Kadre checkout.
- Lifecycle: `OPEN -> CLOSE_QUEUED -> DESTROYING -> CLOSED`. The first CAS wins; every public close, including on the loop thread, queues destruction rather than destroying inline.
- `SurfaceHost.current` returns `null` unless the lifecycle is `OPEN`. Already borrowed renderer handles cannot be revoked; their use after logical close is forbidden by KDoc.
- Other native window operations remain owner-thread-only. This PR documents a Wayland-specific close guarantee, not a new portable cross-backend contract.
- Drain order (PR1 increment): `dispatchPending` with `isClosed`-guarded configure upcalls -> close queue -> `tracker.drainBatch` -> application callbacks. PR2 owns the separate post-close configure-mutation drain and the full five-phase order (`dispatchPending -> close queue -> configure mutations -> tracker.drainBatch -> application callbacks`).
- Known PR1 limitation (M2): a worker `close()` can linearize after an `isClosed` read in a configure upcall but before that upcall's `ackConfigure`/`commit`. Proxies remain alive until `dispatchPending()` returns and the close queue drains, so there is no destruction use-after-free; the residual ack/commit window is not claimed to be impossible. PR2's configure-mutation relocation owns the full ordering.
- Teardown sweeps all registered windows, including `OPEN` and `CLOSE_QUEUED`; never filter the final sweep through `openWindows()`. After the sweep, late close is an idempotent no-op with no arbitrary-thread inline fallback.
- Destruction order is listeners, decoration, toplevel, xdg-surface, surface. Attempt every step, preserve the first failure and attach later failures as `suppressed`; never transition back to `CLOSE_QUEUED`.
- Partial proxies created before a `WaylandWindow` exists are cleaned on the owner thread in `createWindow`. Once a window exists, including installation failure, its destruction uses the close queue.
- kffi managed `close()` methods can mask native destruction errors. Report observable Kotlin failures only and document this limitation; do not claim complete native error reporting.
- TDD: observe each new test fail for the expected reason before implementation, then pass. Keep production adapters `internal`; public ABI changes are not intended. Run `:kadre:checkKotlinAbi` and `:kadre-wayland:checkKotlinAbi`.
- Follow Kadre branch, linear-history, Conventional Commit, PR-template and squash-merge rules. Draft PR, no auto-merge, no direct push to `master`; merge only after explicit tranche approval.
- Required checks: targeted JVM tests, existing native Wayland scenarios plus the new close-marshal scenario, `PR policy`, `build-and-test` and `wayland-native`. If Docker/sway is unavailable locally, state that and use CI.

---

### Task 1: Add the atomic lifecycle and linearized close queue

*Amended in fix round 1 (user ruling: impose registration): `offer()` refuses unregistered commands before any lifecycle CAS, the deferral outcome is removed from `CloseOffer`, and two refusal tests bring the expected total to five.*

**Files:**
- Create: `kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandCloseQueue.kt`
- Create: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandCloseQueueTest.kt`

**Interfaces:**
- Consumes: no earlier task.
- Produces: `WaylandWindowLifecycle`, `WaylandCloseCommand`, `WaylandCloseQueue` and `CloseOffer` for the window/host integration in Task 4.

- [ ] **Step 1: Write the failing lifecycle and queue tests**

```kotlin
package org.graphiks.kadre.wayland

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WaylandCloseQueueTest {
    @Test
    fun concurrentOffersHaveOneWinnerAndOneDestruction() {
        val queue = WaylandCloseQueue()
        val lifecycle = WaylandWindowLifecycle()
        val destructions = AtomicInteger()
        val command = WaylandCloseCommand(lifecycle) { destructions.incrementAndGet() }
        queue.register(command)
        val ready = CountDownLatch(16)
        val start = CountDownLatch(1)
        val offers = Array(16) {
            Thread {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                queue.offer(command) {}
            }
        }
        offers.forEach(Thread::start)
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        offers.forEach { thread -> thread.join(5_000); assertFalse(thread.isAlive) }

        assertFalse(lifecycle.isOpen)
        val drained = queue.drain().first
        assertEquals(1, drained.size)
        drained.forEach(WaylandCloseCommand::destroyOnLoop)
        drained.forEach(WaylandCloseCommand::destroyOnLoop)
        assertEquals(1, destructions.get())
    }

    @Test
    fun cutoffSweepsOpenAndCloseQueuedWindowsExactlyOnce() {
        val queue = WaylandCloseQueue()
        val destructions = AtomicInteger()
        val open = WaylandCloseCommand(WaylandWindowLifecycle()) { destructions.incrementAndGet() }
        val queued = WaylandCloseCommand(WaylandWindowLifecycle()) { destructions.incrementAndGet() }
        queue.register(open); queue.register(queued)
        assertEquals(CloseOffer.QUEUED, queue.offer(queued) {})

        val swept = queue.cutOffAndSweep().first
        (queue.drain().first + swept).forEach(WaylandCloseCommand::destroyOnLoop)
        (queue.drain().first + swept).forEach(WaylandCloseCommand::destroyOnLoop)

        assertEquals(2, destructions.get())
        assertEquals(CloseOffer.ALREADY_CLOSED, queue.offer(open) {})
        assertTrue(swept.contains(open) && swept.contains(queued))
    }

    @Test
    fun offeringAnUnregisteredCommandThrowsAndLeavesLifecycleOpen() {
        val queue = WaylandCloseQueue()
        val lifecycle = WaylandWindowLifecycle()
        val command = WaylandCloseCommand(lifecycle) {}

        assertFailsWith<IllegalStateException> { queue.offer(command) {} }
        assertTrue(lifecycle.isOpen)
    }

    @Test
    fun registerAfterCutoffThrows() {
        val queue = WaylandCloseQueue()
        queue.cutOffAndSweep()

        assertFailsWith<IllegalStateException> {
            queue.register(WaylandCloseCommand(WaylandWindowLifecycle()) {})
        }
    }
}
```

- [ ] **Step 2: Run the test and verify RED**

Run: `./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandCloseQueueTest' --no-daemon --console=plain`

Expected: compilation fails because the lifecycle, command, queue and offer types do not exist.

- [ ] **Step 3: Implement the queue with CAS and cutoff under one lock**

```kotlin
package org.graphiks.kadre.wayland

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

internal enum class WindowLifecycleState { OPEN, CLOSE_QUEUED, DESTROYING, CLOSED }

internal class WaylandWindowLifecycle {
    private val state = AtomicReference(WindowLifecycleState.OPEN)
    val isOpen: Boolean get() = state.get() == WindowLifecycleState.OPEN
    val isCloseQueued: Boolean get() = state.get() == WindowLifecycleState.CLOSE_QUEUED
    fun tryQueue(): Boolean =
        state.compareAndSet(WindowLifecycleState.OPEN, WindowLifecycleState.CLOSE_QUEUED)
    fun beginDestroy(): Boolean =
        state.compareAndSet(WindowLifecycleState.CLOSE_QUEUED, WindowLifecycleState.DESTROYING)
    fun markClosed() { state.set(WindowLifecycleState.CLOSED) }
}

internal enum class CloseOffer { QUEUED, ALREADY_CLOSED }

internal class WaylandCloseCommand(
    val lifecycle: WaylandWindowLifecycle,
    private val destroyAction: () -> Unit,
) {
    fun destroyOnLoop() {
        if (!lifecycle.beginDestroy()) return
        try { destroyAction() } finally { lifecycle.markClosed() }
    }
}

internal class WaylandCloseQueue {
    private val lock = Any()
    private val registered = mutableListOf<WaylandCloseCommand>()
    private val pending = ArrayDeque<WaylandCloseCommand>()
    private val failures = ConcurrentLinkedQueue<Throwable>()
    private var cutOff = false

    fun register(command: WaylandCloseCommand) = synchronized(lock) {
        check(!cutOff) { "cannot register a window after close-queue cutoff" }
        registered += command
    }

    fun offer(command: WaylandCloseCommand, signal: () -> Unit): CloseOffer = synchronized(lock) {
        check(command in registered) { "command must be registered before offer" }
        if (!command.lifecycle.tryQueue()) return@synchronized CloseOffer.ALREADY_CLOSED
        pending.addLast(command)
        try { signal() } catch (failure: Throwable) { failures.add(failure) }
        CloseOffer.QUEUED
    }

    fun drain(): Pair<List<WaylandCloseCommand>, List<Throwable>> = synchronized(lock) {
        val commands = pending.toList()
        val errors = failures.toList()
        pending.clear(); failures.clear()
        commands to errors
    }

    fun cutOffAndSweep(): Pair<List<WaylandCloseCommand>, List<Throwable>> = synchronized(lock) {
        cutOff = true
        val commands = registered.filter { it.lifecycle.tryQueue() || it.lifecycle.isCloseQueued }
        val errors = failures.toList()
        pending.clear(); failures.clear()
        commands to errors
    }
}
```

Registration is mandatory. The first statement of `offer()` inside the queue lock is `check(command in registered) { "command must be registered before offer" }`, before any lifecycle CAS, so `pending ⊆ registered` always holds and the cutoff sweep — which filters only `registered` — can never orphan a queued command whose destroy action would then never run. `offer()` performs the lifecycle CAS and calls `signal` while holding the same lock as `cutOffAndSweep()`. Submission, wakeup and cutoff therefore share one linearization. Because the sweep claims the state of every registered command and `register()` refuses new commands after cutoff, a post-cutoff offer of a registered command fails the `tryQueue()` CAS and returns `ALREADY_CLOSED`; no deferral outcome exists. A close either enters `pending` before cutoff or observes the state already claimed by the final sweep. A signal exception is recorded without removing the command. `destroyOnLoop()` remains idempotent even if a test or teardown supplies the same command twice.

Add a third test where `queue.offer(command) { throw signalFailure }` returns `QUEUED`; assert `queue.drain()` returns both the command and `signalFailure`, then destroy the command and verify its action ran once. Step 1 also pins the registration contract with two refusal tests: offering an unregistered command throws `IllegalStateException` and leaves its lifecycle `OPEN`, and `register()` after `cutOffAndSweep()` throws `IllegalStateException`.

- [ ] **Step 4: Run the test and verify GREEN**

Run: `./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandCloseQueueTest' --no-daemon --console=plain`

Expected: all five tests pass, including exactly one destruction after duplicate drain/sweep delivery, wake-failure recording without command loss, and both registration refusal tests (unregistered offer and register-after-cutoff throw `IllegalStateException`).

- [ ] **Step 5: Commit**

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandCloseQueue.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandCloseQueueTest.kt
git commit -m "fix(kadre): add linearized Wayland close queue"
```

---

### Task 2: Attempt every destruction step and aggregate observable failures

**Files:**
- Create: `kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandWindowCleanup.kt`
- Create: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandWindowCleanupTest.kt`

**Interfaces:**
- Consumes: no native kffi type; each step is a lambda supplied by the owner.
- Produces: `WaylandWindowCleanup`, `throwCombinedFailures(failures)` and `accumulateFailure(primary, cleanup)` for host and loop unwind.

- [ ] **Step 1: Write the failing order/failure test**

```kotlin
package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertFailsWith

class WaylandWindowCleanupTest {
    @Test
    fun everyStepRunsAndLaterFailuresAreSuppressed() {
        val calls = mutableListOf<String>()
        val first = IllegalStateException("decoration")
        val second = IllegalArgumentException("surface")
        val cleanup = WaylandWindowCleanup(listOf(
            { calls += "listeners" },
            { calls += "decoration"; throw first },
            { calls += "toplevel" },
            { calls += "xdg" },
            { calls += "surface"; throw second },
        ))

        val thrown = assertFailsWith<IllegalStateException> { cleanup.destroy() }
        assertSame(first, thrown)
        assertEquals(listOf("listeners", "decoration", "toplevel", "xdg", "surface"), calls)
        assertEquals(listOf<Throwable>(second), thrown.suppressed.toList())
    }
}
```

- [ ] **Step 2: Run RED, implement, then run GREEN**

Run: `./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandWindowCleanupTest' --no-daemon --console=plain`

Expected RED: `WaylandWindowCleanup` is unresolved. Implement:

```kotlin
package org.graphiks.kadre.wayland

internal class WaylandWindowCleanup(private val steps: List<() -> Unit>) {
    fun destroy() {
        val failures = mutableListOf<Throwable>()
        for (step in steps) {
            try { step() } catch (failure: Throwable) { failures += failure }
        }
        throwCombinedFailures(failures)
    }
}

internal fun throwCombinedFailures(failures: List<Throwable>) {
    if (failures.isEmpty()) return
    val primary = failures.first()
    failures.drop(1).forEach { failure ->
        if (failure !== primary) primary.addSuppressed(failure)
    }
    throw primary
}

internal fun accumulateFailure(primary: Throwable?, cleanup: Throwable): Throwable {
    if (primary == null) return cleanup
    if (primary !== cleanup) primary.addSuppressed(cleanup)
    return primary
}
```

Run the same command again. Expected GREEN: all five steps run in order, the first exception is identical and the second is suppressed.

- [ ] **Step 3: Commit**

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandWindowCleanup.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandWindowCleanupTest.kt
git commit -m "fix(kadre): aggregate Wayland window cleanup failures"
```

---

### Task 3: Make surface-handle invalidation lifecycle-aware

**Files:**
- Modify: `kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandWindow.kt:269-298`
- Create: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandSurfaceHostTest.kt`

**Interfaces:**
- Consumes: a lifecycle query `() -> Boolean`; no kffi proxy is needed in the test.
- Produces: `WaylandSurfaceHost(initialSize, isOpen)` whose `current` is immediately `null` when the lifecycle leaves `OPEN`.

- [ ] **Step 1: Write the failing visibility test**

```kotlin
package org.graphiks.kadre.wayland

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.graphiks.kadre.NativeAddress
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalSize

class WaylandSurfaceHostTest {
    @Test
    fun currentDisappearsAsSoonAsLifecycleIsNotOpen() {
        var open = true
        val host = WaylandSurfaceHost(PhysicalSize(10, 20)) { open }
        val surface = NativeSurface.Wayland(NativeAddress(1), NativeAddress(2))
        host.expose(surface)
        assertEquals(surface, host.current)
        open = false
        assertNull(host.current)
    }
}
```

- [ ] **Step 2: Run RED, implement, then run GREEN**

Run: `./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandSurfaceHostTest' --no-daemon --console=plain`

Expected RED: the constructor lambda is unresolved. Change the class to:

```kotlin
internal class WaylandSurfaceHost(
    initialSize: PhysicalSize,
    private val isOpen: () -> Boolean = { true },
) : SurfaceHost {
    @Volatile private var handle: NativeSurface? = null
    override val current: NativeSurface? get() = if (isOpen()) handle else null
    override var sizePx: PhysicalSize = initialSize
        private set
    override var scale: ScaleFactor = ScaleFactor.ONE
        private set
    override val sizeLogical: LogicalSize get() = sizePx.toLogical(scale)
    override val insets: Insets = Insets.ZERO
    fun applyConfigure(size: PhysicalSize, newScale: ScaleFactor) { sizePx = size; scale = newScale }
    fun expose(surface: NativeSurface) { handle = surface }
    fun invalidate() { handle = null }
}
```

Keep the default only so the existing production call still compiles in this task; Task 4 passes `lifecycle::isOpen` and removes the default. The lifecycle check closes the check-then-read race for calls beginning after `close()` returns; a call overlapping close may return the previously borrowed handle, which the KDoc forbids using after logical close.

Run the same test command. Expected GREEN.

- [ ] **Step 3: Commit**

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandWindow.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandSurfaceHostTest.kt
git commit -m "fix(kadre): tie Wayland surface handles to close lifecycle"
```

---

### Task 4: Integrate close with window, host and event-loop ports

*Amended before dispatch (user ruling: “TDD Task4, characterization Task5”): write the Step 6 tests/fixtures and observe their expected RED before the Step 1–5 production changes, then observe GREEN in Step 7. The numbered steps define scope and content, not permission to skip RED.*

**Files:**
- Create: `kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoopPorts.kt`
- Modify: `WaylandWindow.kt`, `WaylandHost.kt`, `WaylandEventLoop.kt`, `WaylandToolkit.kt`
- Modify: `kadre/src/commonMain/kotlin/org/graphiks/kadre/Window.kt:180-186`
- Create: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandEventLoopCloseTest.kt`

**Interfaces:**
- Consumes: Tasks 1–3.
- Produces: the following internal ports. PR2 reuses them for unwind; PR4 changes only `WaylandDisplayOps.flush()` to the typed kffi result.

```kotlin
internal interface WaylandDisplayOps {
    val fileDescriptor: Int
    fun prepareRead(): Int
    fun readEvents(): Boolean
    fun cancelRead()
    fun dispatchPending(): Boolean
    fun flush(): Int
    fun hasError(): Boolean
}

internal interface WaylandHostOps : ApplicationHost {
    val exitRequested: Boolean
    fun install()
    fun dispatchQueued(application: Application): Int
    fun dispatchRequests(application: Application): Int
    fun terminate(application: Application)
    fun clearQueue()
    fun drainCloseCommands()
    fun cutOffAndDestroyWindows()
}
```

- [ ] **Step 1: Add the kffi display adapter and production loop factory**

`KffiWaylandDisplayOps(client)` delegates each method/property directly to `WaylandClient`. Change `WaylandEventLoop`’s primary constructor to accept `WaylandDisplayOps`, `WaylandOutputTracker`, `WaylandHostOps`, `DisplayPoller` and `PosixWakeup`; add this production factory and update `WaylandToolkit.createEventLoop()` to call it:

```kotlin
internal companion object {
    fun create(
        client: WaylandClient,
        tracker: WaylandOutputTracker,
        seat: WaylandSeat?,
        capabilities: SeatCapabilities,
    ): WaylandEventLoop {
        val wakeup = PosixWakeup.open()
        val display = KffiWaylandDisplayOps(client)
        val poller = DisplayPoller(display.fileDescriptor, wakeup.readFd) { wakeup.drain() }
        val host = WaylandHost(client, tracker, wakeup, seat, capabilities)
        return WaylandEventLoop(display, tracker, host, poller, wakeup)
    }
}
```

`WaylandHost` replaces `: ApplicationHost` with `: WaylandHostOps`, which inherits `ApplicationHost`; its concrete kffi constructor remains unchanged so window creation stays in Kadre’s production adapter layer. Inherited `controlFlow` and `now()` are not redeclared in the port.

- [ ] **Step 2: Make `WaylandWindow.close()` enqueue only**

Add constructor parameters `closeQueue: WaylandCloseQueue` and change `wakeUp` to `() -> Boolean`. Add:

```kotlin
private val lifecycle = WaylandWindowLifecycle()
internal val closeCommand = WaylandCloseCommand(lifecycle) {
    WaylandWindowCleanup(cleanupSteps()).destroy()
}
val isClosed: Boolean get() = !lifecycle.isOpen

override fun close() {
    closeQueue.offer(closeCommand) {
        if (!wakeUp()) {
            throw IllegalStateException("Wayland close wakeup failed for window ${id.raw}")
        }
    }
    surfaceHost.invalidate()
}

private fun cleanupSteps(): List<() -> Unit> = buildList {
    listeners.forEach { listener -> add { listener.revoke() } }
    add {
        decoration?.close()
        decoration = null
        observedDecorationMode = null
    }
    add { backend.toplevel.close() }
    add { backend.xdgSurface.close() }
    add { backend.surface.close() }
}
```

Replace `var isClosed = false` with the getter-only `val` above and remove its backing field/setter. Declare `lifecycle` before `surfaceHost`, then construct `surfaceHost` with `WaylandSurfaceHost(attributes.size.toPhysical(ScaleFactor.ONE), lifecycle::isOpen)` and remove the temporary default from the `isOpen` constructor parameter. Move listener revocation and every proxy close out of public `close()` into `cleanupSteps()`. Do not clear redraw/close flags from the calling thread; loop-side delivery already filters non-`OPEN` windows and destruction clears the window state.

- [ ] **Step 3: Register before installation and drain/sweep in the host**

In `WaylandHost.createWindow()`, immediately after constructing `newWindow`, call `closeQueue.register(newWindow.closeCommand)` and `windows.add(newWindow)` before `install()`. Remove the later `windows.add(newWindow)`. Installation failure and `catch` call `newWindow.close()`/`created.close()` as today, but those calls now enqueue. Keep the raw-proxy fallback for failures before a window exists.

Add:

```kotlin
private val closeQueue = WaylandCloseQueue()

override fun drainCloseCommands() {
    destroyCloseCommands(closeQueue.drain())
}

override fun cutOffAndDestroyWindows() {
    destroyCloseCommands(closeQueue.cutOffAndSweep())
}
```

Top-level in `WaylandHost.kt`, outside the host class, and shared with the Step 6 fake so production and test use one destruction/aggregation path:

```kotlin
internal fun destroyCloseCommands(
    result: Pair<List<WaylandCloseCommand>, List<Throwable>>,
) {
    val failures = result.second.toMutableList()
    for (command in result.first) {
        try { command.destroyOnLoop() } catch (failure: Throwable) { failures += failure }
    }
    throwCombinedFailures(failures)
}
```

Pass `closeQueue` and `wakeup::signal` into each new `WaylandWindow`.

- [ ] **Step 4: Drain after native dispatch and sweep before `onExit`**

In `pump()`, insert `host.drainCloseCommands()` immediately after successful `display.dispatchPending()` and before `tracker.drainBatch()`/`deliverBatch()`. Replace direct `client` calls with `display`.

Replace `runBlocking()` with this first exception-preserving version; PR2 expands it to the full callback policy:

```kotlin
override fun runBlocking(application: Application) {
    check(!closed) { "this event loop has been closed" }
    var failure: Throwable? = null
    try {
        host.install()
        application.onStart(host)
        while (!host.exitRequested) {
            pump(application)
            if (host.exitRequested) break
            application.onAboutToWait(host)
        }
    } catch (thrown: Throwable) {
        failure = thrown
    }
    try { host.cutOffAndDestroyWindows() } catch (cleanup: Throwable) {
        failure = accumulateFailure(failure, cleanup)
    }
    try { host.clearQueue() } catch (cleanup: Throwable) {
        failure = accumulateFailure(failure, cleanup)
    }
    if (failure != null) throw failure
    application.onExit(host)
}
```

Thus normal destruction finishes before `onExit`; exceptional unwinding preserves the primary exception and suppresses cleanup failure. PR2 adds `onExit` policy for exceptional starts and producer revocation.

- [ ] **Step 5: Document the Wayland-specific public contract**

Extend `Window.close()` KDoc without changing other backends’ threading rules:

```kotlin
/**
 * Close the window and release its native resources. Idempotent: later calls do nothing.
 *
 * On Wayland, this method may be called from any thread. Logical close and
 * [SurfaceHost.current] invalidation are immediate; native destruction is asynchronous
 * and runs on the event-loop thread on a later turn or during loop teardown. Do not use
 * a previously borrowed native handle after logical close. Other Wayland native window
 * operations remain event-loop-thread-only. Other backends retain their documented
 * threading contracts.
 */
override fun close()
```

- [ ] **Step 6: Prove loop-thread destruction and exceptional sweep with fakes**

Create `WaylandEventLoopCloseTest.kt` with these fixtures:

```kotlin
private class FakeHost : WaylandHostOps {
    override var controlFlow: ControlFlow = ControlFlow.Poll
    override var exitRequested: Boolean = false
    val closeQueue = WaylandCloseQueue()

    override fun now(): Duration = Duration.ZERO
    override fun createWindow(attributes: WindowAttributes): RequestResult<Window> =
        error("not used by this fake")
    override fun createWindow(target: ExternalSurface, attributes: WindowAttributes): RequestResult<Window> =
        error("not used by this fake")
    override fun windows(): List<Window> = emptyList()
    override fun window(id: WindowId): Window? = null
    override fun displays(): DisplayTopology? = null
    override fun gamepads(): GamepadSource? = null
    override fun wakeUp() {}
    override fun exit() { exitRequested = true }
    override fun install() {}
    override fun dispatchQueued(application: Application): Int = 0
    override fun dispatchRequests(application: Application): Int = 0
    override fun terminate(application: Application) { exitRequested = true }
    override fun clearQueue() {}
    override fun drainCloseCommands() = destroyCloseCommands(closeQueue.drain())
    override fun cutOffAndDestroyWindows() = destroyCloseCommands(closeQueue.cutOffAndSweep())
}

private class FakeDisplay : WaylandDisplayOps {
    override val fileDescriptor: Int = 0
    override fun prepareRead(): Int = -1
    override fun readEvents(): Boolean = true
    override fun cancelRead() {}
    override fun dispatchPending(): Boolean = true
    override fun flush(): Int = 0
    override fun hasError(): Boolean = false
}

private class FakeWakeup : PosixWakeup {
    override val readFd: Int = 0
    override fun signal(): Boolean = true
    override fun drain(): Boolean = true
    override fun close() {}
}

private fun newLoop(host: FakeHost): WaylandEventLoop {
    val tracker = WaylandOutputTracker(
        bindOutput = { _, _ -> null },
        roundtrip = { true },
        reportFailure = {},
    )
    return WaylandEventLoop(
        FakeDisplay(),
        tracker,
        host,
        DisplayPoller(0, 0, {}) { _, _, _ -> 0 },
        FakeWakeup(),
    )
}
```

Add this test:

```kotlin
@Test
fun closeDestroysOnLoopBeforeOnExit() {
    val host = FakeHost()
    val loop = newLoop(host)
    val loopThread = Thread.currentThread()
    val destructionThreads = mutableListOf<Thread>()
    val destructionCount = AtomicInteger()
    val command = WaylandCloseCommand(WaylandWindowLifecycle()) {
        destructionThreads += Thread.currentThread()
        destructionCount.incrementAndGet()
    }
    host.closeQueue.register(command)
    assertEquals(CloseOffer.QUEUED, host.closeQueue.offer(command) {})
    var exitCalls = 0
    val application = object : Application {
        override fun onAboutToWait(host: ApplicationHost) { host.exit() }
        override fun onExit(host: ApplicationHost) {
            exitCalls++
            assertEquals(1, destructionCount.get())
        }
    }

    loop.runBlocking(application)
    assertEquals(listOf(loopThread), destructionThreads)
    assertEquals(1, exitCalls)
}
```

Add the exceptional test by offering a command whose action throws `cleanup` from `onAboutToWait`, then throwing `primary` from that same callback. The command is therefore still pending when `runBlocking` enters its cutoff sweep. Assert `runCatching` returns the identical `primary` and `primary.suppressed` contains `cleanup`.

Add the worker/lifecycle test with a real `WaylandWindowLifecycle` and `WaylandSurfaceHost`: expose a `NativeSurface.Wayland`, offer its command from a worker, invalidate from that worker, and assert the worker sees `current == null` while the subsequent loop drain records the loop thread. The real public `Window.close()` path is covered by the sway close-marshal scenario in Task 5.

- [ ] **Step 7: Run targeted tests and ABI checks**

```bash
./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandCloseQueueTest' \
  --tests 'org.graphiks.kadre.wayland.WaylandWindowCleanupTest' \
  --tests 'org.graphiks.kadre.wayland.WaylandSurfaceHostTest' \
  --tests 'org.graphiks.kadre.wayland.WaylandEventLoopCloseTest' \
  --no-daemon --console=plain --stacktrace
./gradlew :kadre:jvmTest :kadre-wayland:test :kadre:checkKotlinAbi \
  :kadre-wayland:checkKotlinAbi --no-daemon --console=plain --stacktrace
```

Expected: all tests pass and both ABI checks pass without a dump update. If a public signature changed accidentally, revert it rather than regenerating the ABI.

- [ ] **Step 8: Commit**

```bash
git add kadre-wayland/src kadre/src/commonMain/kotlin/org/graphiks/kadre/Window.kt
git commit -m "fix(kadre): marshal Wayland window close onto event loop"
```

---

### Task 5: Add the bounded real-compositor close-marshal scenario

*Amended before dispatch (user ruling: “TDD Task4, characterization Task5”): this native scenario is characterization/verification. A first-run GREEN is allowed and must be recorded explicitly; do not fabricate a RED. Scope and final behavior are unchanged.*

**Files:**
- Create: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandCloseDriver.kt`
- Modify: `docker/wayland-preview/run-native-suite.sh`
- Modify: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandCreationFailureWireProbe.kt`
- Modify: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandDecorationDriver.kt`

**Interfaces:**
- Consumes: the integrated close queue from Task 4.
- Produces: a `close-marshal` native scenario whose log proves destruction order before `PHASE onExit`; creation-failure probes wait for the later destruction turn.

- [ ] **Step 1: Add the close-marshal driver**

Implement `main(args)` with scenario `close-marshal`. The application creates one `decorations = true` window under `ControlFlow.Wait`. On the first `SurfaceEvent.Created`, it starts one worker thread that calls `window.close()`, checks `window.surface.current == null` after the call, records `closeReturned = true`, prints `PHASE close-returned`, and then calls `loop.wakeUp()` on the captured `EventLoop` to guarantee a later `onAboutToWait` even if the close signal was already consumed. `onAboutToWait()` exits only after `closeReturned`; `onExit()` prints `PHASE onExit` and increments a counter. The main function uses a daemon watchdog that fails after 10 seconds, closes the loop/toolchain in `finally`, verifies one `onExit`, and prints `RESULT ok` only when all checks pass.

- [ ] **Step 2: Run the scenario with wire debugging and a host-side timeout**

*Amended by the PR #83 CI fix wave (user ruling: "Fusion dans le conteneur"): the helper now merges the container's stdout/stderr inside the container and fails when any container stderr reaches the Docker CLI. All destruction/order/timeout requirements are unchanged.*

Add this helper to `run-native-suite.sh` after `run_scenario`:

```bash
run_wire_scenario() {
  local name=$1
  shift
  local display
  display=$(docker exec "$MAIN" cat /tmp/kadre-wayland-display)
  # Separate-stream regression guard: the Docker CLI preserves order within
  # each container stream but not between them, and the wire log mixes Java
  # markers (container stdout) with WAYLAND_DEBUG (container stderr). The
  # container command must therefore merge its own streams before Docker
  # multiplexes them; this helper captures the CLI streams separately and
  # fails when any container stderr reaches the CLI unmerged. The capture
  # file lives outside LOG_DIR so artifact counts do not change, is printed
  # on failure, and is removed on every path. The exit-code and final
  # RESULT ok checks mirror run_scenario.
  local log="$LOG_DIR/$name.log"
  local err_file
  err_file=$(mktemp "${TMPDIR:-/tmp}/kadre-wire-stderr.XXXXXX")
  local rc
  if timeout 20s docker exec \
    -e XDG_RUNTIME_DIR=/tmp/xdg-runtime \
    -e WAYLAND_DISPLAY="$display" \
    -e WAYLAND_DEBUG=1 \
    "$MAIN" sh -c 'exec "$@" 2>&1' sh \
    /opt/java/openjdk/bin/java \
    --enable-native-access=ALL-UNNAMED \
    -cp '/opt/kadre-conformance:/opt/kadre-conformance/*' \
    "$@" >"$log" 2>"$err_file"; then rc=0; else rc=$?; fi
  if [ -s "$err_file" ]; then
    printf 'run_wire_scenario: %s: container stderr reached the Docker CLI unmerged:\n' "$name" >&2
    cat "$err_file" >&2
    rm -f "$err_file"
    die "$name: container stderr was not merged inside the container"
  fi
  rm -f "$err_file"
  [ "$rc" -eq 0 ] || die "$name exit=$rc"
  [ "$(awk 'NF { last=$0 } END { print last }' "$log")" = 'RESULT ok' ] || die "$name missing RESULT ok"
}
```

Why the merge must occur inside the container: `run_scenario` redirects at the Docker CLI (`>"$log" 2>&1`), and Docker preserves order within each container stream but not between them. The wire log mixes Java phase/PASS/RESULT markers (container stdout) with libwayland `WAYLAND_DEBUG` lines (container stderr), so a CLI-level merge can place `PHASE onExit` before the wire destroys even though the bytecode emits cleanup first — exactly the PR #83 `wayland-native` failure (run `53222294636`, job `164815595667`) that the same-SHA push run did not reproduce. The inner `sh -c 'exec "$@" 2>&1' sh` joins container stderr to stdout before Docker multiplexes the streams, so the log reflects true emission order; `timeout 20s docker exec` stays outside.

How the separate-capture assertion prevents regression: the helper captures the Docker CLI's stdout and stderr separately — the temporary stderr file lives outside `LOG_DIR` so artifact counts do not change, is printed on failure, and is removed on every path — and fails the scenario when the captured CLI stderr is non-empty. Any future change that drops the inner merge, or writes to container stderr outside it, fails deterministically instead of flaking the wire-order assertions. The exit-code and final-`RESULT ok` checks are preserved.

Call `run_wire_scenario close-marshal org.graphiks.kadre.wayland.WaylandCloseDriverKt close-marshal` on the main container. After it returns, assert with `grep -n -m1` that the first destroy lines for `zxdg_toplevel_decoration_v1`, `xdg_toplevel`, `xdg_surface` and `wl_surface` exist, are strictly ordered in that sequence, and all precede the line containing `PHASE onExit`. Fail the scenario if any line is absent or out of order.

Update the script comments/counts from twelve to thirteen scenarios and from nine to ten main-container scenarios; update the final success message to thirteen.

- [ ] **Step 3: Move creation-failure assertions to the later turn**

In `WaylandCreationFailureWireProbe`, set `host.controlFlow = ControlFlow.WaitUntil(host.now() + 16.milliseconds)` at the start of `onStart`, keep the existing refused/valid creation checks, remove the immediate `host.exit()`, and add this callback to the same application:

```kotlin
override fun onAboutToWait(host: ApplicationHost) {
    println("PHASE post-close-turn")
    host.exit()
}
```

The first pump after `onStart` drains both queued closes before this callback. In `WaylandDecorationDriver.runCreationFailureScenario()`, retain the existing destructor-order assertions and add:

```kotlin
val marker = lines.indexOfFirst { line -> line.contains("PHASE post-close-turn") }
verify(
    "all wire destructions precede the post-close turn",
    marker >= 0 && positions.all { it >= 0 && it < marker },
    "marker=$marker positions=$positions",
)
```

Do not relax the decoration → toplevel → xdg_surface → wl_surface order.

- [ ] **Step 4: Run the complete native suite**

```bash
./gradlew :kadre-wayland:waylandConformanceDist --no-daemon --console=plain --stacktrace
docker build -t kadre-wayland-preview-close docker/wayland-preview
bash docker/wayland-preview/run-native-suite.sh \
  "$PWD/kadre-wayland/build/wayland-conformance" \
  kadre-wayland-preview-close "$PWD/build/wayland-native-logs"
```

Expected: all thirteen scenarios end in `RESULT ok`; close-marshal additionally passes the wire-order/before-`onExit` assertions. If Docker/sway cannot run locally, record that explicitly and rely on the `wayland-native` CI job and its artifact.

- [ ] **Step 5: Commit the native scenario**

```bash
git add kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandCloseDriver.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandCreationFailureWireProbe.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandDecorationDriver.kt \
  docker/wayland-preview/run-native-suite.sh
git commit -m "test(kadre): prove Wayland close marshal on sway"
```

Do not push or open the PR in this task. After the SDD final whole-branch review, `finishing-a-development-branch` handles the rebase, push and draft PR with the required headings and exactly one change type. Record the changelog decision and the kffi native-destruction reporting limitation in `Additional Notes`. Wait for `PR policy`, `build-and-test` and `wayland-native`; keep the PR draft with no auto-merge until explicit tranche approval.
