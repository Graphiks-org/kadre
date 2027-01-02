# Wayland Flush Backpressure Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Consume kffi’s typed flush result in Kadre, retain write interest after `WouldBlock`, and poll readable, writable and wake readiness independently without busy-retrying or breaking prepared-read cleanup.

**Architecture:** `DisplayPoller` gains conditional `POLLOUT` and returns independent flags. `WaylandDisplayPump` owns write-pending state and performs `prepareRead -> flush -> poll(POLLIN [+ POLLOUT] + wake) -> read/cancel -> optional writable retry`. The poller, pump, ports and event loop change signature in one atomic task so every commit compiles. Kadre keeps retry policy out of kffi.

**Tech Stack:** Kotlin/JVM 25, Linux `poll(2)`, `PollFd.POLLIN/POLLOUT/POLLERR/POLLHUP/POLLNVAL`, kffi `WaylandFlushResult`, Kadre PR2 display pump, kotlin.test/JUnit 5.

## Global Constraints

- Repository: Kadre; base is PR2 `fix/wayland-exception-safe-dispatch` after review/merge, plus kffi PR `feat/wayland-flush-result` merged and its `1.0.0-SNAPSHOT` published.
- Branch: `fix/wayland-flush-backpressure`; PR title: `fix(kadre): handle Wayland flush backpressure`.
- Use the existing Kadre robustness worktree and rebase onto latest PR2 `master` with `rebase --onto`. Do not use a composite build or edit the kffi checkout.
- The kffi checkpoint is mandatory: `org.graphiks.kffi:wayland:1.0.0-SNAPSHOT` must expose `WaylandClient.flush(): WaylandFlushResult` with `Flushed`, `WouldBlock`, `Failed(errno)`.
- Production order is exactly `prepareRead -> flush -> poll -> read iff readable, otherwise cancel -> dispatchPending -> close queue -> configure mutations -> tracker -> deliver`.
- `WouldBlock` retains buffered requests and write interest. Never busy-retry: one initial flush per prepared-read turn and at most one retry when `POLLOUT` reports writable.
- Writable-only retries flush without `readEvents`; readable+writable handles both; terminal flags win over `POLLOUT`; wake/deadline cancels prepared read without forgetting write interest.
- `Poll` and `WaitUntil` keep their deadlines while output is blocked. Fatal flush errno or `POLLERR/HUP/NVAL` terminates after prepared-read cleanup.
- Preserve PR2 primary/suppressed behavior. A `readEvents()` call counts as completed even when it returns `false`.
- Migrate all seven Kadre managed call sites: one in `WaylandEventLoop.kt`, one each in `WaylandDecorationDriver.kt`, `WaylandResizeDriver.kt`, `WaylandLivenessDriver.kt`, and three in `VirtualPointerDrag.kt`. Do not touch `WaylandInput.flush()` or `System.out/err.flush()`.
- Test-only helpers stay under `src/test`; production code explicitly handles every flush result.
- TDD with observed RED/GREEN. Each task below ends in a compilable, testable state. Keep changes internal and run Kadre ABI checks. Draft PR, no auto-merge/direct push; merge consecutively after the approved kffi merge and explicit tranche approval.
- Required verification: targeted JVM tests, `:kadre:jvmTest`, both Kadre ABI checks, all fourteen native scenarios, `PR policy`, `build-and-test` and `wayland-native`. Do not claim the optional real-EAGAIN flood unless actually executed with a watchdog.

---

### Task 1: Atomically migrate poller, pump, ports and event loop

**Files:**
- Modify: `DisplayPoller.kt`, `WaylandDisplayPump.kt`, `WaylandEventLoopPorts.kt`, `WaylandEventLoop.kt`
- Modify: `DisplayPollerTest.kt`, `WaylandDisplayPumpTest.kt`, `WaylandEventLoopCloseTest.kt`, `WaylandEventLoopUnwindTest.kt`

**Interfaces:**
- Consumes: PR2 `WaylandDisplayOps`, `WaylandDisplayPump`, `WaylandPoller` and kffi `WaylandFlushResult`.
- Produces: the following types, with no remaining `PollOutcome` reference when the task ends.

```kotlin
internal data class PollFlags(
    val readable: Boolean = false,
    val writable: Boolean = false,
    val wake: Boolean = false,
    val interrupted: Boolean = false,
    val failed: Boolean = false,
)

internal fun interface WaylandPoller {
    fun poll(timeoutMillis: Int, watchWrite: Boolean): PollFlags
}
```

`WaylandDisplayOps.flush()` and its kffi adapter become `fun flush(): WaylandFlushResult`.

- [ ] **Step 1: Write the failing poller tests**

Extend `TEST_EVENTS` with `output = 0x04` and add this reader beside `setRevents`:

```kotlin
private fun MemorySegment.eventsAt(index: Int): Short =
    get(ValueLayout.JAVA_SHORT, index * PollFd.SIZE_BYTES + 4)
```

Add:

```kotlin
@Test
fun readWriteAndWakeAreIndependent() {
    var drained = false
    val poller = DisplayPoller(3, 4, { drained = true }, TEST_EVENTS) { descriptors, _, _ ->
        descriptors.setRevents(0, (TEST_EVENTS.input.toInt() or TEST_EVENTS.output.toInt()).toShort())
        descriptors.setRevents(1, TEST_EVENTS.input)
        2
    }
    assertEquals(
        PollFlags(readable = true, writable = true, wake = true),
        poller.poll(-1, watchWrite = true),
    )
    assertTrue(drained)
}

@Test
fun writeInterestIsConditional() {
    val requested = mutableListOf<Short>()
    val poller = DisplayPoller(3, 4, {}, TEST_EVENTS) { descriptors, _, _ ->
        requested += descriptors.eventsAt(0)
        0
    }
    poller.poll(0, watchWrite = false)
    poller.poll(0, watchWrite = true)
    assertEquals(TEST_EVENTS.input, requested[0])
    assertEquals((TEST_EVENTS.input.toInt() or TEST_EVENTS.output.toInt()).toShort(), requested[1])
}

@Test
fun terminalFailureWinsOverWritable() {
    val poller = DisplayPoller(3, 4, {}, TEST_EVENTS) { descriptors, _, _ ->
        descriptors.setRevents(0, (TEST_EVENTS.output.toInt() or TEST_EVENTS.hangup.toInt()).toShort())
        1
    }
    assertEquals(PollFlags(failed = true), poller.poll(-1, watchWrite = true))
}
```

Update every existing `poller.poll(...)` call to pass `watchWrite = false`; retain EINTR/timeout as `PollFlags(interrupted = true)` and hangup as `PollFlags(failed = true)`.

- [ ] **Step 2: Write the failing pump tests and their fixtures**

Define these fixtures in `WaylandDisplayPumpTest.kt`:

```kotlin
private class FakeDisplay(
    private val flushResults: ArrayDeque<WaylandFlushResult> = arrayDequeOf(WaylandFlushResult.Flushed),
    private val readResult: Boolean = true,
    private val readFailure: Throwable? = null,
    private val cancelFailure: Throwable? = null,
    private val prepareResult: Int = 0,
) : WaylandDisplayOps {
    var flushCalls = 0
    var readCalls = 0
    var cancelCalls = 0
    override val fileDescriptor: Int = 0
    override fun prepareRead(): Int = prepareResult
    override fun flush(): WaylandFlushResult { flushCalls++; return flushResults.removeFirst() }
    override fun readEvents(): Boolean {
        readCalls++
        readFailure?.let { throw it }
        return readResult
    }
    override fun cancelRead() { cancelCalls++; cancelFailure?.let { throw it } }
    override fun dispatchPending(): Boolean = true
    override fun hasError(): Boolean = false
}

private class FakePoller(vararg outcomes: PollFlags) : WaylandPoller {
    private val outcomes = ArrayDeque(outcomes.asList())
    val watchWriteValues = mutableListOf<Boolean>()
    var callCount = 0
    var failure: Throwable? = null
    override fun poll(timeoutMillis: Int, watchWrite: Boolean): PollFlags {
        callCount++
        watchWriteValues += watchWrite
        failure?.let { throw it }
        return if (outcomes.isEmpty()) PollFlags(interrupted = true) else outcomes.removeFirst()
    }
}
```

Add these tests:

```kotlin
@Test
fun wouldBlockRetriesOnlyWhenWritableThenClearsInterest() {
    val display = FakeDisplay(arrayDequeOf(
        WaylandFlushResult.WouldBlock,
        WaylandFlushResult.WouldBlock,
        WaylandFlushResult.Flushed,
    ))
    val poll = FakePoller(PollFlags(writable = true), PollFlags(interrupted = true))
    val pump = WaylandDisplayPump(display, poll)

    pump.awaitEvents(0)
    assertEquals(2, display.flushCalls)
    assertEquals(0, display.readCalls)
    assertEquals(1, display.cancelCalls)
    assertEquals(listOf(true), poll.watchWriteValues)

    pump.awaitEvents(0)
    assertEquals(3, display.flushCalls)
    assertEquals(listOf(true, false), poll.watchWriteValues)
}

@Test
fun readableAndWritableReadsThenRetriesWithoutCancel() {
    val display = FakeDisplay(
        arrayDequeOf(WaylandFlushResult.WouldBlock, WaylandFlushResult.Flushed),
        readResult = true,
    )
    val pump = WaylandDisplayPump(display, FakePoller(PollFlags(readable = true, writable = true)))
    val flags = pump.awaitEvents(0)
    assertTrue(flags.readable && flags.writable)
    assertEquals(1, display.readCalls)
    assertEquals(2, display.flushCalls)
    assertEquals(0, display.cancelCalls)
}

@Test
fun wakeRetainsWriteInterestAndCancelsRead() {
    val display = FakeDisplay(arrayDequeOf(
        WaylandFlushResult.WouldBlock,
        WaylandFlushResult.WouldBlock,
    ))
    val poll = FakePoller(PollFlags(wake = true), PollFlags(wake = true))
    val pump = WaylandDisplayPump(display, poll)
    pump.awaitEvents(-1)
    pump.awaitEvents(-1)
    assertEquals(listOf(true, true), poll.watchWriteValues)
    assertEquals(2, display.cancelCalls)
    assertEquals(0, display.readCalls)
}

@Test
fun fatalFlushAndTerminalPollDoNotRetry() {
    val fatalDisplay = FakeDisplay(arrayDequeOf(WaylandFlushResult.Failed(5)))
    val fatalPoll = FakePoller(PollFlags(writable = true))
    assertEquals(PollFlags(failed = true), WaylandDisplayPump(fatalDisplay, fatalPoll).awaitEvents(0))
    assertEquals(1, fatalDisplay.flushCalls)
    assertEquals(0, fatalPoll.callCount)
    assertEquals(1, fatalDisplay.cancelCalls)

    val terminalDisplay = FakeDisplay(arrayDequeOf(WaylandFlushResult.WouldBlock))
    val terminalPoll = FakePoller(PollFlags(writable = true, failed = true))
    assertEquals(
        PollFlags(writable = true, failed = true),
        WaylandDisplayPump(terminalDisplay, terminalPoll).awaitEvents(0),
    )
    assertEquals(1, terminalDisplay.flushCalls)
    assertEquals(0, terminalDisplay.readCalls)
    assertEquals(1, terminalDisplay.cancelCalls)
}
```

Migrate the PR2 cancellation tests to `PollFlags`: poll exception plus cancel exception preserves primary/suppressed; read exception cancels; `readEvents == false` does not cancel; nonzero `prepareRead` performs no flush and returns `PollFlags(interrupted = true)`. Use `FakePoller.failure`, `FakeDisplay.readFailure`, `cancelFailure` and `prepareResult` for those cases. Preserve the PR2 `cancelFailed` assertions so the toolkit’s broken-connection path remains covered after the flush refactor.

- [ ] **Step 3: Run RED**

```bash
./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.DisplayPollerTest' \
  --tests 'org.graphiks.kadre.wayland.WaylandDisplayPumpTest' \
  --no-daemon --console=plain
```

Expected: compilation fails on the new `PollFlags`, two-argument `WaylandPoller` and typed `WaylandDisplayOps.flush()` signatures. This RED is recorded only after the kffi snapshot checkpoint is satisfied.

- [ ] **Step 4: Implement all production signature changes atomically**

Add `output: Short = PollFd.POLLOUT` to `PollEventBits`, populate it in `posix()`, and make `DisplayPoller` implement `WaylandPoller`. Replace `DisplayPoller.poll` with:

```kotlin
override fun poll(timeoutMillis: Int, watchWrite: Boolean): PollFlags {
    Arena.ofConfined().use { arena ->
        val descriptors = PollFd.allocate(arena, 2)
        val displayInterest = if (watchWrite) {
            (events.input.toInt() or events.output.toInt()).toShort()
        } else {
            events.input
        }
        PollFd.set(descriptors, 0, displayFd, displayInterest)
        PollFd.set(descriptors, 1, wakeFd, events.input)
        val ready = try {
            pollCall(descriptors, 2, timeoutMillis)
        } catch (failure: PosixException) {
            return if (failure.errno == EINTR_ERRNO) {
                PollFlags(interrupted = true)
            } else {
                PollFlags(failed = true)
            }
        }
        if (ready < 0) return PollFlags(failed = true)
        if (ready == 0) return PollFlags(interrupted = true)

        val displayEvents = PollFd.revents(descriptors, 0).toInt()
        val wakeEvents = PollFd.revents(descriptors, 1).toInt()
        if (displayEvents and events.terminal != 0 || wakeEvents and events.terminal != 0) {
            return PollFlags(failed = true)
        }
        val wake = wakeEvents and events.input.toInt() != 0
        if (wake) drainWake()
        return PollFlags(
            readable = displayEvents and events.input.toInt() != 0,
            writable = watchWrite && displayEvents and events.output.toInt() != 0,
            wake = wake,
        )
    }
}
```

Replace `WaylandDisplayPump` with:

```kotlin
internal class WaylandDisplayPump(
    private val display: WaylandDisplayOps,
    private val poller: WaylandPoller,
) {
    internal var cancelFailed: Boolean = false
        private set
    private var writePending = false

    fun awaitEvents(timeoutMillis: Int): PollFlags {
        if (display.prepareRead() != 0) return PollFlags(interrupted = true)
        var readCompleted = false
        var primary: Throwable? = null
        try {
            when (display.flush()) {
                WaylandFlushResult.Flushed -> writePending = false
                WaylandFlushResult.WouldBlock -> writePending = true
                is WaylandFlushResult.Failed -> return PollFlags(failed = true)
            }
            val flags = poller.poll(timeoutMillis, writePending)
            if (flags.failed) return flags
            if (flags.readable) {
                val read = display.readEvents()
                readCompleted = true
                if (!read) return PollFlags(failed = true)
            }
            if (flags.writable && writePending) {
                when (display.flush()) {
                    WaylandFlushResult.Flushed -> writePending = false
                    WaylandFlushResult.WouldBlock -> writePending = true
                    is WaylandFlushResult.Failed -> return PollFlags(failed = true)
                }
            }
            return flags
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

Import `org.graphiks.kffi.wayland.managed.WaylandFlushResult`. In `WaylandEventLoop.pump()`, delete the standalone pre-prepare `display.flush()` and use:

```kotlin
val flags = displayPump.awaitEvents(pollTimeoutMillis(flow, host.now()))
if (flags.failed || display.hasError()) {
    host.terminate(application)
    return
}
if (!display.dispatchPending()) {
    host.terminate(application)
    return
}
host.drainCloseCommands()
host.drainConfigureCommands()
val displayEvents = tracker.drainBatch()
val delivered = deliverBatch(
    displayEvents,
    deliverDisplay = { application.onDeviceEvent(it) },
    deliverWindows = { host.dispatchQueued(application) + host.dispatchRequests(application) },
)
if (host.exitRequested) return
if (delivered > 0 || flags.wake) return
```

Keep the existing control-flow branch unchanged; `flags.interrupted` is not a bare application wake. Delete `PollOutcome` and update every fake display/poller in the close/unwind tests to the new signatures, returning `WaylandFlushResult.Flushed` by default.

- [ ] **Step 5: Run GREEN and commit one compilable production change**

```bash
./gradlew :kadre-wayland:test --tests 'org.graphiks.kadre.wayland.DisplayPollerTest' \
  --tests 'org.graphiks.kadre.wayland.WaylandDisplayPumpTest' \
  --tests 'org.graphiks.kadre.wayland.WaylandEventLoopCloseTest' \
  --tests 'org.graphiks.kadre.wayland.WaylandEventLoopUnwindTest' \
  --no-daemon --console=plain --stacktrace
./gradlew :kadre:jvmTest :kadre-wayland:test :kadre:checkKotlinAbi \
  :kadre-wayland:checkKotlinAbi --no-daemon --console=plain --stacktrace
```

Expected: all targeted/portable tests and ABI checks pass. Then:

```bash
git add kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/DisplayPoller.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandDisplayPump.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoopPorts.kt \
  kadre-wayland/src/main/kotlin/org/graphiks/kadre/wayland/WaylandEventLoop.kt \
  kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland
git commit -m "fix(kadre): retain Wayland flush backpressure state"
```

---

### Task 2: Migrate the six test-driver calls

**Files:**
- Create: `kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland/WaylandFlushTestSupport.kt`
- Modify: `WaylandDecorationDriver.kt:201`, `WaylandResizeDriver.kt:311`, `WaylandLivenessDriver.kt:137`, `VirtualPointerDrag.kt:33,40,48`

**Interfaces:**
- Consumes: Task 1’s published typed result.
- Produces: test-only `WaylandClient.flushForDriver()`; production does not use it.

- [ ] **Step 1: Add the helper and replace the six calls**

```kotlin
package org.graphiks.kadre.wayland

import org.graphiks.kffi.wayland.managed.WaylandClient
import org.graphiks.kffi.wayland.managed.WaylandFlushResult

/** Drivers either roundtrip next or return to the loop, which retains WouldBlock write interest. */
internal fun WaylandClient.flushForDriver() {
    when (val result = flush()) {
        WaylandFlushResult.Flushed, WaylandFlushResult.WouldBlock -> Unit
        is WaylandFlushResult.Failed ->
            throw IllegalStateException("Wayland flush failed (errno=${result.errno})")
    }
}
```

Replace one call each in decoration/resize/liveness and three in `VirtualPointerDrag` with `flushForDriver()`. Preserve every `check(client.roundtrip())` and the resize exception handling. These tests already cover the driver behavior, so run them before and after this refactor; no artificial RED is needed for a signature migration.

- [ ] **Step 2: Verify the inventory mechanically**

```bash
git grep -n 'flush() >= 0\|flush() < 0' -- kadre-wayland || true
git grep -n 'flushForDriver()' -- kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland | \
  grep -v 'WaylandFlushTestSupport.kt' | wc -l
git grep -n 'PollOutcome' -- kadre-wayland/src || true
```

Expected: no old integer comparison, `6` helper calls excluding the declaration, and no `PollOutcome`. Review remaining `flush()` occurrences manually: production calls belong to the pump/kffi adapter, test calls to the helper or typed assertions, and `WaylandInput.flush()` is unchanged.

- [ ] **Step 3: Run portable verification and commit**

```bash
./gradlew :kadre:jvmTest :kadre-wayland:test :kadre:checkKotlinAbi \
  :kadre-wayland:checkKotlinAbi --no-daemon --console=plain --stacktrace
git add kadre-wayland/src/test/kotlin/org/graphiks/kadre/wayland
git commit -m "test(kadre): migrate Wayland drivers to typed flush results"
```

Expected: BUILD SUCCESSFUL and both ABI checks pass.

---

### Task 3: Run native regression evidence and open the coordinated draft PR

**Files:**
- No new production file; record any unexecuted optional flood test in PR notes.

**Interfaces:**
- Consumes: Tasks 1–2 and the published kffi snapshot.
- Produces: review evidence for the coordinated kffi → Kadre merge window.

- [ ] **Step 1: Run all fourteen native scenarios**

```bash
./gradlew :kadre-wayland:waylandConformanceDist --no-daemon --console=plain --stacktrace
docker build -t kadre-wayland-preview-flush docker/wayland-preview
bash docker/wayland-preview/run-native-suite.sh \
  "$PWD/kadre-wayland/build/wayland-conformance" \
  kadre-wayland-preview-flush "$PWD/build/wayland-native-logs"
```

Expected: all fourteen scenarios remain green, including close-marshal and unwind. Fake pump tests are the authority for `WouldBlock`; do not claim a real EAGAIN flood without a separate bounded SIGSTOP/SIGCONT log.

- [ ] **Step 2: Rebase and verify against the exact snapshot**

Rebase onto latest PR2 `master`, confirm `gradle/libs.versions.toml` selects `org.graphiks.kffi:wayland:1.0.0-SNAPSHOT` and root configuration revalidates changing modules, then rerun Task 2’s portable command. Do not add a composite build or init-script dependency substitute.

- [ ] **Step 3: Open the draft PR with the breaking-window note**

Push `fix/wayland-flush-backpressure` and open a draft PR titled `fix(kadre): handle Wayland flush backpressure` with required headings, one change type and explicit changelog decision. `Additional Notes` must state:

```text
BREAKING CHANGE: this PR requires the typed-flush kffi snapshot. Kadre master cannot
compile between the kffi merge and this consecutive Kadre merge. The two PRs must be
squash-merged consecutively after explicit tranche approval, with no Kadre publication
between them. Real EAGAIN flood coverage was not executed unless its bounded log is attached.
```

- [ ] **Step 4: Stop at the review checkpoint**

Wait for `PR policy`, `build-and-test` and `wayland-native`. Keep the PR draft and enable no auto-merge. After explicit approval, merge kffi first, wait for snapshot publication, then rebase/retarget/verify and squash-merge this PR immediately afterward.
