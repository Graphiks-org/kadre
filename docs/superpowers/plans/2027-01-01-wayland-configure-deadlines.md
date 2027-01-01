# Wayland Configure and Deadlines Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Round positive sub-millisecond waits up to 1 ms, enforce Wayland fixed-size policy at the first configure, and open the initial decoration gate after 5 seconds with an unknown mode and one timeout warning.

**Architecture:** The PR2 configure processor gains an injectable clock, a first-configure size clamp and a decoration deadline. `WaylandHost` exposes the earliest pending decoration deadline so `pollTimeoutMillis` can cap even an infinite `Wait`; the processor evaluates its gate on every drain, including a drain with no new native event.

**Tech Stack:** Kotlin/JVM 25, `kotlin.time.Duration`, Kadre PR2 configure processor and PR4 display pump, kotlin.test fake clock/native sink, Docker/sway.

## Global Constraints

- Repository: Kadre; base is PR4 `fix/wayland-flush-backpressure` after its coordinated review/merge. Rebase onto latest `master` with `rebase --onto`.
- Branch: `fix/wayland-configure-deadlines`; PR title: `fix(kadre): harden Wayland configure and deadlines`.
- Use the existing Kadre robustness worktree. Preserve PR1 close order, PR2 exception unwind and PR4 flush/write-interest behavior.
- Positive `WaitUntil` remainders round to at least 1 ms; expired deadlines return 0; the cap remains `Int.MAX_VALUE`.
- For `resizable=false`, fixed-size wins: after the first configure, native `min = max = configured size`. `minSize` is applied only when `resizable=true`; contradictory attributes are never silently combined. Runtime resizable changes keep the existing clamp-to-current-size behavior.
- Decoration deadline starts after the first commit and uses `ApplicationHost.now()` through an injected `() -> Duration`. At 5 seconds without a mode, open the gate with unknown mode and one timeout warning; never synthesize SSD/CSD mode. A real later mode is recorded.
- The decoration deadline caps the poll timeout so `ControlFlow.Wait` wakes without compositor events. Processor drain evaluates the gate even when its raw queue is empty.
- Preserve the existing independent one-shot client-side-decoration warning; the new timeout warning is also one-shot. Do not claim a single warning across two different causes.
- TDD with observed RED/GREEN, internal adapters only, existing Kadre ABI checks, draft PR/no auto-merge/direct push, and explicit approval before merge.
- Required verification: targeted fake-clock/native-sink tests, all portable/ABI checks, all fifteen native scenarios, `PR policy`, `build-and-test` and `wayland-native`. If sway cannot run locally, state that and use CI evidence only.

---

### Task 1: Round sub-millisecond remainders and cap poll by decoration deadline

**Files:**
- Modify: `kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoop.kt:171-182`
- Modify: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/PollTimeoutTest.kt`

**Interfaces:**
- Consumes: PR4 `WaylandDisplayPump.awaitEvents(timeoutMillis)`.
- Produces: `pollTimeoutMillis(flow, now, decorationDeadline = null): Int`; existing two-argument call sites remain source-compatible through the default.

- [ ] **Step 1: Write the failing rounding/deadline tests**

Add `import kotlin.time.Duration.Companion.microseconds` and these tests:

```kotlin
@Test
fun positiveSubMillisecondRemainderRoundsUpToOneMillisecond() {
    val now = 1000.milliseconds
    assertEquals(1, pollTimeoutMillis(ControlFlow.WaitUntil(now + 500.microseconds), now))
}

@Test
fun decorationDeadlineCapsEvenAnInfiniteWait() {
    val now = 1000.milliseconds
    assertEquals(1, pollTimeoutMillis(ControlFlow.Wait, now, now + 500.microseconds))
    assertEquals(0, pollTimeoutMillis(ControlFlow.Wait, now, now))
    assertEquals(0, pollTimeoutMillis(ControlFlow.Wait, now, now - 1.milliseconds))
}

@Test
fun earlierOfFlowAndDecorationDeadlineWins() {
    val now = 1000.milliseconds
    assertEquals(
        5,
        pollTimeoutMillis(ControlFlow.WaitUntil(now + 16.milliseconds), now, now + 5.milliseconds),
    )
    assertEquals(
        16,
        pollTimeoutMillis(ControlFlow.WaitUntil(now + 16.milliseconds), now, now + 50.milliseconds),
    )
    assertEquals(-1, pollTimeoutMillis(ControlFlow.Wait, now, null))
}
```

- [ ] **Step 2: Run RED**

Run: `./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.PollTimeoutTest' --no-daemon --console=plain`

Expected: the sub-millisecond assertion returns `0` instead of `1`, and the three-argument calls do not compile until the new parameter is added. Add the parameter with its default first if needed to isolate the behavioral RED, run again, and record the `0` versus `1` failure before implementing the rounding.

- [ ] **Step 3: Implement the timeout calculation**

```kotlin
internal fun pollTimeoutMillis(
    flow: ControlFlow,
    now: Duration,
    decorationDeadline: Duration? = null,
): Int {
    val flowTimeout = when (flow) {
        ControlFlow.Poll -> 0
        ControlFlow.Wait -> -1
        is ControlFlow.WaitUntil -> {
            val remaining = flow.deadline - now
            if (remaining <= Duration.ZERO) {
                0
            } else {
                remaining.inWholeMilliseconds
                    .coerceAtLeast(1L)
                    .coerceAtMost(MAX_TIMEOUT_MILLIS)
                    .toInt()
            }
        }
    }
    if (flowTimeout == 0 || decorationDeadline == null) return flowTimeout
    val remaining = decorationDeadline - now
    if (remaining <= Duration.ZERO) return 0
    val deadlineTimeout = remaining.inWholeMilliseconds
        .coerceAtLeast(1L)
        .coerceAtMost(MAX_TIMEOUT_MILLIS)
        .toInt()
    return if (flowTimeout < 0) deadlineTimeout else minOf(flowTimeout, deadlineTimeout)
}
```

- [ ] **Step 4: Run GREEN and commit**

Run the same targeted command; expected all old and new timeout tests pass. Then:

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoop.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/PollTimeoutTest.kt
git commit -m "fix(kadre): round Wayland wait deadlines up to one millisecond"
```

---

### Task 2: Add fixed-size and decoration-timeout policy to the configure processor

**Files:**
- Modify: `kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessor.kt`
- Modify: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessorTest.kt`

**Interfaces:**
- Consumes: PR2 processor/sink.
- Produces: the extended sink and processor below; Task 3 connects them to `WaylandWindow` and `WaylandHost`.

Extend `WaylandConfigureSink` temporarily with defaults so the PR2 production sink still compiles in this isolated processor task; Task 3 removes these defaults and requires explicit production implementations:

```kotlin
val resizable: Boolean get() = true
fun clampSize(size: PhysicalSize) {}
```

Add `now` after the existing `warn` parameter, also with a temporary default for this task. New tests use named arguments; Task 3 removes the default and migrates every PR2 call to an explicit clock:

```kotlin
internal class WaylandConfigureProcessor(
    private val sink: WaylandConfigureSink,
    private val decorationExpected: Boolean,
    private val windowId: Long,
    private val warn: (String) -> Unit,
    private val now: () -> Duration = { Duration.ZERO },
    private val decorationTimeout: Duration = 5.seconds,
)
```

- [ ] **Step 1: Write the failing fixed-size tests**

Extend the fake sink with `override var resizable = true` and `override fun clampSize(size: PhysicalSize)` recording `clamp:${size.width}x${size.height}`. Add:

```kotlin
@Test
fun firstConfigureClampsFixedSizeToConfiguredSize() {
    val sink = FakeSink().apply { resizable = false }
    val processor = WaylandConfigureProcessor(
        sink = sink,
        decorationExpected = false,
        windowId = 7,
        warn = {},
        now = { Duration.ZERO },
    )
    processor.enqueue(RawWindowConfigure.ToplevelSize(640, 400))
    processor.enqueue(RawWindowConfigure.XdgSerial(42))
    processor.drain()
    assertEquals(
        listOf("ack:42", "apply:640x400", "clamp:640x400", "commit", "expose", "created:640x400"),
        sink.calls,
    )
}

@Test
fun resizableConfigureDoesNotClamp() {
    val sink = FakeSink().apply { resizable = true }
    val processor = WaylandConfigureProcessor(
        sink = sink,
        decorationExpected = false,
        windowId = 7,
        warn = {},
        now = { Duration.ZERO },
    )
    processor.enqueue(RawWindowConfigure.ToplevelSize(640, 400))
    processor.enqueue(RawWindowConfigure.XdgSerial(42))
    processor.drain()
    assertFalse(sink.calls.any { it.startsWith("clamp:") })
}
```

- [ ] **Step 2: Write the failing fake-clock timeout tests**

```kotlin
@Test
fun decorationTimeoutOpensGateWithoutAnotherNativeEvent() {
    var current = Duration.ZERO
    val warnings = mutableListOf<String>()
    val sink = FakeSink()
    val processor = WaylandConfigureProcessor(
        sink = sink,
        decorationExpected = true,
        windowId = 7,
        now = { current },
        warn = { warnings += it },
        decorationTimeout = 5.seconds,
    )
    processor.startDecorationDeadline()
    processor.enqueue(RawWindowConfigure.ToplevelSize(640, 400))
    processor.enqueue(RawWindowConfigure.XdgSerial(42))

    current = 4999.milliseconds
    processor.drain()
    assertEquals(emptyList(), sink.calls)
    assertEquals(5.seconds, processor.pollDeadline)

    current = 5.seconds
    processor.drain()
    assertEquals("ack:42", sink.calls.first())
    assertEquals(1, warnings.size)
    assertContains(warnings.single(), "unknown mode")
    assertNull(processor.pollDeadline)

    processor.drain()
    assertEquals(1, warnings.size)
    assertEquals(1, sink.calls.count { it.startsWith("created:") })
}

@Test
fun realModeAfterTimeoutDoesNotCreateAnotherSurface() {
    var current = Duration.ZERO
    val sink = FakeSink()
    val processor = WaylandConfigureProcessor(
        sink = sink,
        decorationExpected = true,
        windowId = 7,
        warn = {},
        now = { current },
        decorationTimeout = 5.seconds,
    )
    processor.startDecorationDeadline()
    processor.enqueue(RawWindowConfigure.ToplevelSize(640, 400))
    processor.enqueue(RawWindowConfigure.XdgSerial(42))
    current = 5.seconds
    processor.drain()
    processor.enqueue(RawWindowConfigure.DecorationMode(WaylandDecorationMode.ServerSide))
    processor.drain()
    assertEquals(1, sink.calls.count { it.startsWith("created:") })
}
```

`pollDeadline` is a `Duration?` internal read-only property. The fake clock is a captured mutable `Duration`, not a production test hook.

- [ ] **Step 3: Run RED**

Run: `./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.WaylandConfigureProcessorTest' --no-daemon --console=plain`

Expected: compilation fails for `resizable`, `clampSize`, `startDecorationDeadline` and `pollDeadline`; after adding only those signatures, the behavioral tests fail because no clamp/timeout exists.

- [ ] **Step 4: Implement the policy**

Add these members to the processor:

```kotlin
private var decorationDeadline: Duration? = null
private var decorationTimedOut = false

internal val pollDeadline: Duration?
    get() = if (decorationExpected && !configured && !decorationTimedOut && observedDecorationMode == null) {
        decorationDeadline
    } else {
        null
    }

fun startDecorationDeadline() {
    if (decorationExpected && decorationDeadline == null) {
        decorationDeadline = now() + decorationTimeout
    }
}
```

Change `drain()` to call `applyPendingConfigure()` once after the event loop as well as after each event:

```kotlin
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
    applyPendingConfigure()
}
```

Replace the decoration gate and first-configure block in `applyPendingConfigure()` with:

```kotlin
if (decorationExpected && observedDecorationMode == null && !decorationTimedOut) {
    val deadline = decorationDeadline ?: return
    if (now() < deadline) return
    decorationTimedOut = true
    warn(
        "kadre: no decoration mode after ${decorationTimeout.inWholeMilliseconds} ms " +
            "on window $windowId; continuing with unknown mode",
    )
}

// After pendingSerial/pendingSize are cleared:
sink.ackConfigure(serial)
val previous = sink.sizePx
val first = !configured
sink.applyConfigure(requested, sink.scale)
if (first && !sink.resizable) sink.clampSize(requested)
sink.commit()
if (first) {
    configured = true
    val native = sink.nativeSurface()
    sink.expose(native)
    sink.deliver(WindowEvent.Surface(SurfaceEvent.Created(native, requested, sink.scale)))
    return
}
```

Keep the existing resized-event branch unchanged. The final no-event `applyPendingConfigure()` is what lets a poll wake at the deadline open a gate whose two configure halves arrived earlier.

- [ ] **Step 5: Run GREEN and commit**

Run the same targeted command; expected fixed-size, timeout, no-event wake and existing handshake tests pass. Then:

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessor.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessorTest.kt
git commit -m "fix(kadre): enforce Wayland configure size and decoration deadlines"
```

---

### Task 3: Connect clock, size limits and poll deadline to production

**Files:**
- Modify: `WaylandWindow.kt`, `WaylandHost.kt`, `WaylandEventLoop.kt`, `WaylandEventLoopPorts.kt`, `WaylandConfigureProcessor.kt`
- Modify: `kadre/src/commonMain/kotlin/org/graphiks/kadre/Window.kt`
- Modify: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandConfigureProcessorTest.kt`
- Modify: PR1/PR2/PR4 fake hosts in `WaylandEventLoopCloseTest.kt`, `WaylandEventLoopUnwindTest.kt` and flush tests

**Interfaces:**
- Consumes: Task 2 processor and Task 1 timeout function.
- Produces: `WaylandHostOps.nextDecorationDeadline(): Duration?` and production sink `resizable`/`clampSize` implementations.

- [ ] **Step 1: Inject the host clock and start the deadline after the first commit**

Pass `now = ::now` from `WaylandHost.createWindow()` into each `WaylandWindow`. At the end of `install()`, assign:

```kotlin
configureProcessor = WaylandConfigureProcessor(
    sink = sink,
    decorationExpected = decoration != null,
    windowId = id.raw,
    warn = ::reportDecorationWarning,
    now = now,
)
```

Remove the temporary default from the processor’s `now` parameter and remove the default bodies from `WaylandConfigureSink.resizable`/`clampSize`. Update every PR2 processor test call to pass `now = { Duration.ZERO }` explicitly and every fake sink to implement `resizable`/`clampSize`; no production no-op default remains.

Extend the production sink with:

```kotlin
override val resizable: Boolean get() = waylandChrome.resizable
override fun clampSize(size: PhysicalSize) {
    backend.toplevel.setMinSize(size.width, size.height)
    backend.toplevel.setMaxSize(size.width, size.height)
}
```

Change `requestFirstConfigure()` to:

```kotlin
internal fun requestFirstConfigure() {
    backend.surface.commit()
    configureProcessor?.startDecorationDeadline()
}
```

Expose `internal val decorationPollDeadline: Duration? get() = configureProcessor?.pollDeadline`.

- [ ] **Step 2: Apply `minSize` only for resizable windows**

Replace the initial size block in `WaylandChrome.applyInitialState()` with:

```kotlin
if (attributes.resizable) {
    attributes.minSize?.let { size ->
        val result = setMinSize(size)
        if (result is RequestResult.Failure) return result
    }
} else {
    clampToCurrentSize()
}
```

Keep title/appId/fullscreen handling and the runtime `resizable` setter unchanged. The initial fixed clamp uses creation size; Task 2 replaces it with configured size at the first configure.

- [ ] **Step 3: Expose the earliest deadline and cap the pump timeout**

Add to `WaylandHostOps`:

```kotlin
fun nextDecorationDeadline(): Duration?
```

Implement in `WaylandHost`:

```kotlin
override fun nextDecorationDeadline(): Duration? =
    openWindows().mapNotNull { it.decorationPollDeadline }.minOrNull()
```

Update every fake host to return `null` by default. In `WaylandEventLoop.pump()`, replace the timeout call with:

```kotlin
val flags = displayPump.awaitEvents(
    pollTimeoutMillis(flow, host.now(), host.nextDecorationDeadline()),
)
```

Add one fake-loop test where `ControlFlow.Wait` has no display event, the fake host returns a deadline 1 ms ahead, and the fake poller records the requested timeout before returning `PollFlags(interrupted = true)`. Assert the timeout is `1`, then advance the fake clock to the deadline and verify `drainConfigureCommands()` opens the pending gate and delivers `Created`, causing `onAboutToWait` to run. This proves the wake path rather than only the arithmetic.

- [ ] **Step 4: Document the contradictory-attribute policy**

Add KDoc to `WindowAttributes.minSize`/`resizable` and `WindowChrome.resizable`:

```kotlin
/**
 * Wayland policy: when [resizable] is `false`, fixed-size wins. [minSize] is not
 * combined with it; after the first configure, native minimum and maximum both equal
 * the configured size. When [resizable] is `true`, [minSize] is applied normally.
 * Runtime changes to [WindowChrome.resizable] clamp to the current size on Wayland.
 */
```

Do not change signatures or claim the same policy for other backends.

- [ ] **Step 5: Run portable/ABI verification and commit**

```bash
./gradlew :kadre:jvmTest :kadre-wayland:test :kadre:checkKotlinAbi \
  :kadre-wayland:checkKotlinAbi --no-daemon --console=plain --stacktrace
git add kadre-wayland/src kadre/src/commonMain/kotlin/org/graphiks/kadre/Window.kt
git commit -m "fix(kadre): cap Wayland polls by configure deadlines"
```

Expected: all portable tests and ABI checks pass without a dump update.

---

### Task 4: Add fixed-size sway coverage and verify the tranche

**Files:**
- Modify: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandResizeDriver.kt`
- Modify: `docker/wayland-preview/run-native-suite.sh`

**Interfaces:**
- Consumes: the production fixed-size policy and PR4 `flushForDriver()` test helper.
- Produces: a `fixed-size` native scenario; existing `ssd` and `opt-out` remain the normal decoration coverage.

- [ ] **Step 1: Add a `fixed-size` scenario to the resize driver**

Add `runFixedSizeScenario()` and a `FixedSizeApplication` with this creation request:

```kotlin
host.createWindow(
    WindowAttributes(
        title = "kadre — Wayland fixed-size test",
        appId = "org.graphiks.kadre.fixed-size",
        size = LogicalSize(800.0, 480.0),
        minSize = LogicalSize(64.0, 64.0),
        visible = true,
        resizable = false,
        decorations = false,
    ),
)
```

Set `ControlFlow.WaitUntil(host.now() + 16.milliseconds)` and a 5-second scenario deadline. On every `Created`/`Resized`, allocate a buffer through the window’s own client, require its dimensions to equal the delivered size, call `attachAndCommit`, then `flushForDriver()`, and retire the previous buffer only after the replacement is attached. Record the initial size and any later size different from it.

After the initial `Created`, reuse `ResizeReadinessTracker` until two sway IPC reads 100 ms apart are identical. Send exactly:

```kotlin
SwayIpc.command("[app_id=\"org.graphiks.kadre.fixed-size\"] resize set 640 400")
```

Observe for another 100 ms while rearming the 16 ms flow. Final assertions are:

```kotlin
check(initialSize == PhysicalSize(800, 480))
check(latestSize == initialSize)
check(unexpectedSizes.isEmpty())
```

Print `RESULT ok` only if creation, buffer dimensions, the sway command and all final assertions pass. Clean up buffer/window/loop/toolchain in `finally` and retain a watchdog so a wedge fails instead of hanging.

- [ ] **Step 2: Register the fifteenth scenario**

Add to the main container:

```bash
run_scenario fixed-size "$RUN" "$MAIN" org.graphiks.kadre.wayland.WaylandResizeDriverKt fixed-size
```

Update `main(args)` to dispatch `fixed-size` to `runFixedSizeScenario()`. Update script comments/counts from fourteen to fifteen scenarios and from eleven to twelve main-container scenarios, including the final success message.

- [ ] **Step 3: Run all verification**

```bash
./gradlew :kadre:jvmTest :kadre-wayland:test :kadre:checkKotlinAbi \
  :kadre-wayland:checkKotlinAbi --no-daemon --console=plain --stacktrace
./gradlew :kadre-wayland:waylandConformanceDist --no-daemon --console=plain --stacktrace
docker build -t kadre-wayland-preview-configure docker/wayland-preview
bash docker/wayland-preview/run-native-suite.sh \
  "$PWD/kadre-wayland/build/wayland-conformance" \
  kadre-wayland-preview-configure "$PWD/build/wayland-native-logs"
```

Expected: all fifteen scenarios pass, including normal SSD/opt-out, fixed-size, close-marshal and unwind. Fake-clock tests are the authority for the 5-second no-mode timeout; do not claim a real compositor timeout unless a dedicated compositor scenario actually executed it.

- [ ] **Step 4: Commit and open the final stacked draft PR**

```bash
git add kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandResizeDriver.kt \
  docker/wayland-preview/run-native-suite.sh
git commit -m "test(kadre): prove Wayland fixed-size policy on sway"
```

Rebase/retarget onto the latest PR4 `master`, rerun verification, and open a draft PR titled `fix(kadre): harden Wayland configure and deadlines` with the required template and explicit changelog decision. Record any native timeout scenario not executed. Wait for all required checks and explicit tranche approval; no auto-merge.
