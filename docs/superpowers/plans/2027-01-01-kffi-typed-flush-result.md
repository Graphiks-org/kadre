# kffi Typed Wayland Flush Result Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace kffi `WaylandClient.flush(): Int` directly with `WaylandFlushResult`, capture errno immediately, and migrate every kffi test call site without retaining a compatibility API.

**Architecture:** A small public sealed result owns the API contract in `kffi-wayland`. A pure internal classifier makes success, `EAGAIN`, fatal errno and missing-errno behavior unit-testable without a compositor. `WaylandClient` remains responsible only for the native downcall and immediate `__errno_location` read; Kadre will own retry policy in its follow-up PR.

**Tech Stack:** Kotlin 2.x, JVM 25, Java FFM `MethodHandle`/`MemorySegment`, Gradle 9.7, kotlin.test/JUnit 5, libwayland-client, Linux `__errno_location`.

## Global Constraints

- Repository: `https://github.com/Graphiks-org/kffi`; base `eba4a0ed68d488793fdf56a7ef51e69ecc8e4954` (`origin/master`).
- Branch: `feat/wayland-flush-result`; PR title: `feat(shared): return typed Wayland flush results`.
- Create the isolated execution worktree with the `using-git-worktrees`/`vibe:worktree` skill. Do not edit the existing checkout on `feat/objc-process-activation`.
- This is a direct breaking refactor. Do not keep `flush(): Int`, an alias, a deprecated overload or a parallel permanent API.
- Production responsibilities stay in their owning library: native flush and errno capture here; retry/`POLLOUT` policy in Kadre.
- Do not change the raw `wlDisplayFlush` binding or the raw handle uses in `WaylandIntegrationTest.kt`; they are not calls to `WaylandClient.flush()`.
- Do not touch `System.out.flush()`, `System.err.flush()` or unrelated `flush()` methods.
- kffi has no `.api` dumps and no `checkKotlinAbi`/`updateKotlinAbi` tasks at this base. Do not invent or invoke them.
- Update `CHANGELOG.md`; the squash commit and PR notes must contain `BREAKING CHANGE`.
- Branch prefixes, linear history, Conventional Commits, PR headings and squash-only merge follow `CONTRIBUTING.md`. No merge commits, direct pushes to `master`, auto-merge or agent authorship/`Co-authored-by` trailers. Verify Git identity before every commit.
- Open a draft PR for tranche review. Merge only after explicit user approval, then wait for the `1.0.0-SNAPSHOT` publication before the Kadre flush PR.
- Required verification: `:kffi-wayland:jvmTest`, `scripts/run-wayland-integration.sh` on Linux with sway, `PR policy` and required CI. If native execution is unavailable locally, say so and use CI rather than claiming local execution.

---

### Task 1: Pin the typed result and errno classification with pure tests

**Files:**
- Create: `kffi-wayland/src/jvmMain/kotlin/org/graphiks/kffi/wayland/managed/WaylandFlushResult.kt`
- Create: `kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/managed/WaylandFlushResultTest.kt`

**Interfaces:**
- Consumes: `LinuxErrno.EAGAIN` and `LinuxErrno.ENOSYS` from `kffi-posix`.
- Produces: `WaylandFlushResult.Flushed`, `WaylandFlushResult.WouldBlock`, `WaylandFlushResult.Failed(errno)` and `classifyFlushResult(returnCode, readErrno)` for Task 2.

- [ ] **Step 1: Write the failing classifier tests**

```kotlin
package org.graphiks.kffi.wayland.managed

import kotlin.test.Test
import kotlin.test.assertEquals
import org.graphiks.kffi.posix.LinuxErrno

class WaylandFlushResultTest {
    @Test
    fun successDoesNotReadErrno() {
        var reads = 0
        val result = classifyFlushResult(1) { reads++; LinuxErrno.EAGAIN }
        assertEquals(WaylandFlushResult.Flushed, result)
        assertEquals(WaylandFlushResult.Flushed, classifyFlushResult(0) { null })
        assertEquals(0, reads)
    }

    @Test
    fun eagainIsWouldBlockAndReadsErrnoOnce() {
        var reads = 0
        val result = classifyFlushResult(-1) { reads++; LinuxErrno.EAGAIN }
        assertEquals(WaylandFlushResult.WouldBlock, result)
        assertEquals(1, reads)
    }

    @Test
    fun fatalErrnoIsPreserved() {
        val result = classifyFlushResult(-1) { 5 }
        assertEquals(WaylandFlushResult.Failed(5), result)
    }

    @Test
    fun unavailableErrnoIsEnosys() {
        val result = classifyFlushResult(-1) { null }
        assertEquals(WaylandFlushResult.Failed(LinuxErrno.ENOSYS), result)
    }
}
```

- [ ] **Step 2: Run the tests and verify RED for the expected reason**

Run: `./gradlew :kffi-wayland:jvmTest --tests 'org.graphiks.kffi.wayland.managed.WaylandFlushResultTest' --no-daemon --console=plain`

Expected: compilation fails because `WaylandFlushResult` and `classifyFlushResult` do not exist.

- [ ] **Step 3: Add the minimal result and classifier**

```kotlin
package org.graphiks.kffi.wayland.managed

import org.graphiks.kffi.posix.LinuxErrno

/** Result of one `wl_display_flush` call. Retry policy belongs to the caller. */
public sealed class WaylandFlushResult {
    /** The native call completed; any previously buffered request was flushed. */
    public data object Flushed : WaylandFlushResult()

    /** Not all bytes could be written; retry when the display becomes writable. */
    public data object WouldBlock : WaylandFlushResult()

    /** The flush failed with [errno]. */
    public data class Failed(public val errno: Int) : WaylandFlushResult()
}

internal fun classifyFlushResult(
    returnCode: Int,
    readErrno: () -> Int?,
): WaylandFlushResult {
    if (returnCode >= 0) return WaylandFlushResult.Flushed
    val errno = readErrno() ?: LinuxErrno.ENOSYS
    return if (errno == LinuxErrno.EAGAIN) {
        WaylandFlushResult.WouldBlock
    } else {
        WaylandFlushResult.Failed(errno)
    }
}
```

- [ ] **Step 4: Run the tests and verify GREEN**

Run: `./gradlew :kffi-wayland:jvmTest --tests 'org.graphiks.kffi.wayland.managed.WaylandFlushResultTest' --no-daemon --console=plain`

Expected: all four tests pass; the success test proves that errno is not read after a successful call.

- [ ] **Step 5: Commit**

```bash
git add kffi-wayland/src/jvmMain/kotlin/org/graphiks/kffi/wayland/managed/WaylandFlushResult.kt \
  kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/managed/WaylandFlushResultTest.kt
git commit -m "feat(shared): add typed Wayland flush results"
```

---

### Task 2: Replace the managed native flush and capture errno immediately

**Files:**
- Modify: `kffi-wayland/src/jvmMain/kotlin/org/graphiks/kffi/wayland/Wayland_h.kt:797-825`
- Modify: `kffi-wayland/src/jvmMain/kotlin/org/graphiks/kffi/wayland/managed/WaylandClient.kt:454-466`
- Modify: `kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/WaylandClientIntegrationTest.kt:851-862`

**Interfaces:**
- Consumes: `classifyFlushResult` from Task 1 and the existing private `waylandErrnoLocation` pattern.
- Produces: `WaylandClient.flush(): WaylandFlushResult` and internal `currentNativeErrno(): Int?`.

- [ ] **Step 1: Expose the established errno read inside the module**

Place this immediately after `waylandErrnoLocation` in `Wayland_h.kt`; do not replace the existing `invokeNativePoll` behavior.

```kotlin
internal fun currentNativeErrno(): Int? {
    val location = waylandErrnoLocation ?: return null
    return (location.invokeExact() as MemorySegment).get(ValueLayout.JAVA_INT, 0L)
}
```

- [ ] **Step 2: Replace `flush(): Int` directly**

Add `import org.graphiks.kffi.wayland.currentNativeErrno` and replace the old method with:

```kotlin
/**
 * Flushes buffered requests. `EAGAIN` is returned as [WaylandFlushResult.WouldBlock];
 * another native failure preserves its immediately captured errno. A closed client
 * reports synthetic Linux `EBADF`; an unavailable native symbol reports `ENOSYS`.
 * As before, flush failure does not itself set [hasError].
 */
public fun flush(): WaylandFlushResult {
    if (closed.get()) return WaylandFlushResult.Failed(EBADF)
    val handle = wlDisplayFlush ?: return WaylandFlushResult.Failed(LinuxErrno.ENOSYS)
    val returnCode = handle.invoke(display) as Int
    return classifyFlushResult(returnCode, ::currentNativeErrno)
}
```

Add this file-private constant near the other errno constants:

```kotlin
private const val EBADF: Int = 9
```

The classifier call is the next operation after the downcall returns a negative value; no other native call may be inserted before `currentNativeErrno()` reads errno.

- [ ] **Step 3: Migrate the coherent integration assertion and add the closed-client case**

In `prepareReadCancelReadAndFlushStayCoherent`, replace `assertTrue(it.flush() >= 0)` with:

```kotlin
assertEquals(WaylandFlushResult.Flushed, it.flush())
```

Add:

```kotlin
@Test
fun flushAfterCloseReportsBadf() {
    requireCompositorEnvironment()
    val client = WaylandClient.connect()
    assertNotNull(client)
    client.close()
    assertEquals(WaylandFlushResult.Failed(9), client.flush())
}
```

Add the import `org.graphiks.kffi.wayland.managed.WaylandFlushResult` if the test does not already import it.

- [ ] **Step 4: Compile every test source and run the pure managed tests**

Run: `./gradlew :kffi-wayland:jvmTest --tests 'org.graphiks.kffi.wayland.managed.*' --no-daemon --console=plain`

Expected: main and all test sources compile, and the pure managed tests pass. The 13 wire-probe calls that ignore the return value remain source-compatible at this intermediate commit, but they are not fully migrated until Task 3; do not mark the PR ready yet.

- [ ] **Step 5: Commit**

```bash
git add kffi-wayland/src/jvmMain/kotlin/org/graphiks/kffi/wayland/Wayland_h.kt \
  kffi-wayland/src/jvmMain/kotlin/org/graphiks/kffi/wayland/managed/WaylandClient.kt \
  kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/WaylandClientIntegrationTest.kt
git commit -m "feat(shared): replace raw Wayland flush return codes" \
  -m "BREAKING CHANGE: WaylandClient.flush(): Int is replaced by WaylandFlushResult."
```

---

### Task 3: Migrate all 13 SHM wire-probe call sites with a test-only helper

**Files:**
- Create: `kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/WaylandFlushTestSupport.kt`
- Modify: `kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/WaylandShmRetireWireProbe.kt:116,333,341,366,381,400,447,483,497,539,580,601,624`

**Interfaces:**
- Consumes: `WaylandClient.flush(): WaylandFlushResult` from Task 2.
- Produces: `WaylandClient.flushForWireProbe()` for test code only. Production code must not use this shortcut.

- [ ] **Step 1: Add the test-only migration helper**

```kotlin
package org.graphiks.kffi.wayland

import org.graphiks.kffi.wayland.managed.WaylandClient
import org.graphiks.kffi.wayland.managed.WaylandFlushResult

/** Wire probes pump or roundtrip after this call, which retries a WouldBlock flush. */
internal fun WaylandClient.flushForWireProbe() {
    when (val result = flush()) {
        WaylandFlushResult.Flushed, WaylandFlushResult.WouldBlock -> Unit
        is WaylandFlushResult.Failed ->
            throw IllegalStateException("wl_display_flush failed (errno=${result.errno})")
    }
}
```

- [ ] **Step 2: Replace each of the 13 managed flush calls**

Replace `client.flush()` at line 116 with `client.flushForWireProbe()` and every `session.client.flush()` at lines 333, 341, 366, 381, 400, 447, 483, 497, 539, 580, 601 and 624 with `session.client.flushForWireProbe()`. Preserve the surrounding attach, retire, close and phase ordering exactly.

- [ ] **Step 3: Verify the inventory mechanically**

Run:

```bash
git grep -n 'flush() >= 0\|flush() < 0' -- kffi-wayland || true
git grep -n '\.flush()' -- kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/WaylandShmRetireWireProbe.kt | \
  grep -v 'System\.\(out\|err\)\.flush()' || true
git grep -n 'flushForWireProbe()' -- kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/WaylandShmRetireWireProbe.kt | wc -l
```

Expected: the first two searches print no managed old-signature call; the count is `13`. Raw `wlDisplayFlush.invokeExact` uses in `WaylandIntegrationTest.kt` remain unchanged.

- [ ] **Step 4: Run JVM tests**

Run: `./gradlew :kffi-wayland:jvmTest --no-daemon --console=plain`

Expected: BUILD SUCCESSFUL, including compilation of every migrated probe.

- [ ] **Step 5: Run the real Wayland integration suite**

Run: `scripts/run-wayland-integration.sh`

Expected: `WaylandClientIntegrationTest`, `WaylandShmRetireIntegrationTest` and the other filtered integration classes pass on Linux with sway. This executes the new `Flushed` assertion, the closed-client `EBADF` assertion and all 13 migrated probe calls. If sway is unavailable, record the limitation and run the required CI job instead.

- [ ] **Step 6: Commit**

```bash
git add kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/WaylandFlushTestSupport.kt \
  kffi-wayland/src/jvmTest/kotlin/org/graphiks/kffi/wayland/WaylandShmRetireWireProbe.kt
git commit -m "test(shared): migrate Wayland flush wire probes"
```

---

### Task 4: Document the breaking change and verify the PR

**Files:**
- Modify: `CHANGELOG.md` under `## [Unreleased]`

**Interfaces:**
- Consumes: the exact public signature and synthetic errno behavior from Tasks 1–2.
- Produces: release notes and a reviewable draft PR; no production interface changes.

- [ ] **Step 1: Add a bullet to the existing `### Changed` section under `[Unreleased]`**

```markdown
- **Breaking:** `WaylandClient.flush()` now returns `WaylandFlushResult` instead of `Int`.
  Callers must handle `Flushed`, `WouldBlock` and `Failed(errno)`. `EAGAIN` maps to
  `WouldBlock`; a closed client maps to `Failed(EBADF)` and an unavailable native symbol
  or errno read maps to `Failed(ENOSYS)`. Flush failures still do not set `hasError()` by
  themselves. Retry and `POLLOUT` policy remain caller-owned.
```

Insert the bullet at the start of the existing `### Changed` section (line 206 at the pinned base); do not create a duplicate heading.

- [ ] **Step 2: Run final local verification**

```bash
./gradlew :kffi-wayland:jvmTest --no-daemon --console=plain
scripts/run-wayland-integration.sh
git diff --check
git status --short
```

Expected: both test commands pass when the native prerequisites exist, no whitespace errors, and only the intended files are modified. Record any native test that could not run locally.

- [ ] **Step 3: Commit the release note**

```bash
git add CHANGELOG.md
git commit -m "docs(shared): document typed Wayland flush breaking change"
```

- [ ] **Step 4: Rebase and open the draft PR**

Rebase on the latest `master` without a merge commit, verify the Git author is the human maintainer, then push `feat/wayland-flush-result` and open a draft PR titled `feat(shared): return typed Wayland flush results`. Use the exact headings `Description`, `Type of Change`, `Checklist`, `Screenshots (if applicable)` and `Additional Notes`; select exactly one change type and record the changelog/documentation decisions.

The squash commit body and `Additional Notes` must include:

```text
BREAKING CHANGE: WaylandClient.flush(): Int is replaced by WaylandFlushResult.
Migrate every caller to Flushed, WouldBlock and Failed(errno). Kadre master cannot
compile between this kffi merge and the consecutive Kadre flush merge; external
snapshot consumers must migrate as well.
```

- [ ] **Step 5: Verify CI and stop for tranche review**

Expected: `PR policy`, `wayland-integration`, the required `tests` matrix jobs and other required CI are green. Keep the PR draft, enable no auto-merge, and wait for explicit user approval. After an approved squash merge, verify that the `1.0.0-SNAPSHOT` publication completes before releasing the Kadre flush PR from its checkpoint.
