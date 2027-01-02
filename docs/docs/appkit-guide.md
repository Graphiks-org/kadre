# AppKit consumer guide

This page documents the consumer experience of `org.graphiks:kadre-appkit`, the
macOS backend of `kadre`. Every `kotlin` code block on this page is a verbatim
excerpt of one compiled file,
`kadre-appkit/src/test/kotlin/org/graphiks/kadre/appkit/guide/AppKitConsumerGuideSnippet.kt`,
and the last block of this page is that whole file. The snippet compiles against
the real public API with warnings as errors (`:kadre-appkit:compileTestKotlin`);
no Gradle task, scenario or driver runs it, and behavioral acceptance stays with
the native scenarios cited in [Verification](#verification).

The French translation keeps all fenced code blocks, including shell comments,
byte-identical; only prose outside those blocks is translated.

## Coordinates and repositories

The AppKit backend is published under the `org.graphiks` group, next to the
portable contract `org.graphiks:kadre`:

```kotlin
dependencies {
    implementation("org.graphiks:kadre-appkit:1.0.0-SNAPSHOT")
}
```

At runtime it also resolves the kffi bindings `org.graphiks.kffi:objc` and
`org.graphiks.kffi:posix` in `1.0.0-SNAPSHOT`. Those snapshots come from the
Sonatype snapshots repository, so a snapshot consumer declares it next to
`mavenCentral()` — snapshots only, so a released coordinate never resolves from
it:

```kotlin
repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}
```

The default development version is `1.0.0-SNAPSHOT`; a release line is selected
with `-PreleaseVersion=...` and needs a released kffi first. These coordinates
and repositories are taken from this repository's build configuration
(`settings.gradle.kts`, `kadre-appkit/build.gradle.kts`,
`gradle/libs.versions.toml`).

## JVM startup

AppKit gates window creation on the process main thread, so the JVM must start
with `-XstartOnFirstThread`; the kffi bindings go through the
`java.lang.foreign` FFM API, so it also needs
`--enable-native-access=ALL-UNNAMED`:

```bash
java -XstartOnFirstThread --enable-native-access=ALL-UNNAMED -cp your-app.jar your.MainKt
```

`EventLoop.runBlocking` must be called on that same process main thread, and at
most one AppKit event loop may be active per process: nested or concurrent
`runBlocking` calls are refused. `runBlocking` releases the active-loop guard
when it returns, so a sequential run with a new loop may follow; closing a loop
is terminal for it — a closed loop cannot run again. The entry point looks like
this:

```kotlin
/**
 * Entry point of the guide example. `runBlocking` must run on the process main
 * thread, which is why the JVM starts with `-XstartOnFirstThread`. At most one
 * AppKit event loop may be active per process: nested or concurrent
 * `runBlocking` calls are refused. `runBlocking` releases the active-loop guard
 * when it returns, so a sequential run with a NEW loop may follow; the `finally`
 * here only closes this loop, and a closed loop cannot run again.
 */
fun main() {
    val toolkit = AppKitToolkit()
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(GuideApplication(toolkit, loop))
    } finally {
        loop.close()
    }
}
```

## A complete example: game and debug windows

The example creates two windows in `Application.onStart`: a game window with
`activateOnShow = true`, so showing it also makes it key, and a debug window with
`activateOnShow = false`, shown without being made key (a later native click can
still focus it). Both are `resizable = true` and `visible = true`, which
Borderless fullscreen requires:

```kotlin
        // The game window activates on show; the debug window is shown without
        // being made key. Both are resizable and visible, which Borderless
        // fullscreen requires.
        val gameResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide game",
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
        )
        val createdGame = gameResult.getOrNull()
        if (createdGame == null) {
            host.exit()
            return
        }
        gameId = createdGame.id
        windows[createdGame.id] = createdGame

        val debugResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide debug",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = false,
            ),
        )
        val createdDebug = debugResult.getOrNull()
        if (createdDebug == null) {
            host.exit()
            return
        }
        windows[createdDebug.id] = createdDebug
```

Every event arrives under its own `WindowId`, so routing is per window, never
per application, and each window's state is kept under its own id:

```kotlin
    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        // Every event arrives under its own WindowId: route per window, never
        // per application, and keep each window's state under its own id.
        when (event) {
            is WindowEvent.Surface -> onSurfaceEvent(window, event.event)
            WindowEvent.RedrawRequested -> render(window)
            WindowEvent.CloseRequested -> closeWindow(window)
            is WindowEvent.Focused -> onFocusChanged(window, event.focused)
            is WindowEvent.Key -> onKeyEvent(window, event)
            else -> Unit
        }
    }
```

Surface lifecycle events carry the renderer responsibilities, per window: every
window keeps its own swapchain state keyed by its `WindowId`.
`SurfaceEvent.Created` builds that window's swapchain from its native handle and
drawable size, `SurfaceEvent.Resized` resizes only that window's swapchain
(AppKit keeps the same `CAMetalLayer` across resizes, so the handle is not
replaced), and `SurfaceEvent.Lost` releases only that window's swapchain — from
that callback on, that window's `SurfaceHost.current` reads `null` and the loss
is terminal for it. Closing the debug window therefore never disturbs the game
window's rendering:

```kotlin
    private fun onSurfaceEvent(window: WindowId, event: SurfaceEvent) {
        // Per-window renderer state: each event updates only the entry of the
        // window it arrives under.
        when (event) {
            is SurfaceEvent.Created -> {
                // Renderer responsibility: build the swapchain of THIS window
                // from its native handle and its drawable size.
                val surface = event.surface
                if (surface is NativeSurface.MetalLayer) {
                    metalLayers[window] = surface
                }
                drawableSizes[window] = event.sizePx
            }
            is SurfaceEvent.Resized -> {
                // Renderer responsibility: resize the swapchain of THIS window
                // to its new drawable size. AppKit keeps the same CAMetalLayer
                // across resizes, so the handle is not replaced.
                drawableSizes[window] = event.sizePx
            }
            SurfaceEvent.Lost -> {
                // Renderer responsibility: release the swapchain of THIS window
                // only. From this callback on, that window's surface.current
                // reads null and the loss is terminal for it; the other window
                // keeps its own state and keeps rendering.
                metalLayers.remove(window)
                drawableSizes.remove(window)
                fullscreenWindows.remove(window)
            }
        }
    }
```

One user action can still yield one event per window: Cmd-Q and the application
terminate delegate fan out exactly one `CloseRequested` to every open window through
the host. For Cmd-Q, the key window's own `Key` event is delivered first. Its logical
value follows the real modifiers (q/Q for plain Cmd-Q); detection separately
translates with Command alone and ignores extra modifiers only for that check.
Detection never uses a physical keycode, and Command keyDowns skip text
interpretation.

## Display geometry

`ApplicationHost.displays()` answers the current display topology. A `Monitor` can expose its
full bounds in the same global, primary-relative, top-left logical point space that
`WindowChrome.setPosition` consumes: the primary display's top-left corner is the origin,
other displays keep positive or negative coordinates, and backing scale factors do not
rescale the space. `Monitor.bounds` is `null` when the backend cannot honestly provide that
space — never substitute a fabricated `(0, 0)` origin — and its size is the exact logical
size of the native sample, not a value derived back from the rounded `sizePx`, which would
lose fractional points at non-integer scales. `Monitor.boundsPx` exposes the same sample in
physical pixels: it derives from the exact logical bounds only when every display shares one
scale, rounding the origin the same way the physical size rounds, and stays `null` in
mixed-scale topologies rather than fabricating a physical origin. The example places the debug window 24/32
points inside the first secondary display that reports bounds:

```kotlin
        // Display geometry: Monitor.bounds is the full display bounds in the same global,
        // primary-relative, top-left logical point space that WindowChrome.setPosition
        // consumes, so a debug window can be placed inside a secondary display. bounds is
        // null when the backend cannot honestly provide that space; never substitute a
        // fabricated (0, 0) origin.
        val topology = host.displays()
        if (topology != null) {
            val secondaryBounds = topology.monitors()
                .firstOrNull { it !== topology.primary }
                ?.bounds
            if (secondaryBounds != null) {
                val target = LogicalPosition(
                    secondaryBounds.origin.x + 24.0,
                    secondaryBounds.origin.y + 32.0,
                )
                createdDebug.chrome?.setPosition(target)
            }
        }
```

Bounds are a sample taken at query time, not a streamed topology: there is no hotplug
notification, and full `frame` bounds are not `visibleFrame` (menu bar, Dock and usable-area
behavior stay outside this contract).

Validation status: the conversions and the second-monitor placement above are proved by
deterministic fake-source tests (right/above/left arrangements, negative origins, fractional
sizes, mixed scales, and an independent raw-frame round-trip). They are not a substitute for
a real two-display/Retina run, which remains a manual follow-up.

## Logical keys and shortcuts

`WindowEvent.Key.physical` is layout-independent. `WindowEvent.Key.logical` is
translated from the active Unicode layout through kffi's `UCKeyTranslate`; games
can therefore use physical positions for layout-independent controls and logical
values for layout-aware shortcuts. The mapper samples the current source lazily
at most once per loop turn and caches translations by keycode, Carbon modifiers
and keyboard type; the cache is invalidated when the source changes.

`logical` is `null` when no translation was attempted because no Unicode layout is
available or a release has no stored press. Modifier keys never consult the layout
and report `null`; Fn is not delivered. `Key.Unidentified` means that a layout was
consulted but its result cannot be represented. `Key.Dead` reports an armed dead
key, with its standalone accent when available. A release reuses the logical value
stored for its press. Dead-key composition remains owned by AppKit, and the mapper
retains no dead-key state.

## Secondary-thread requests

`Window.requestRedraw` and `Window.requestClose` must run on the loop thread: on
AppKit, an off-thread call on an open window throws `IllegalStateException`. A
secondary thread — an asset loader, a network callback — therefore flips a flag
and calls `EventLoop.wakeUp()`, which is safe from any thread; the request
itself is then issued on the loop thread from `onAboutToWait` or `onWindowEvent`,
for the window concerned — the example asks a redraw for every open window:

```kotlin
        // Secondary-thread request pattern: off-thread requestRedraw and
        // requestClose calls throw, so a worker thread (an asset loader, a
        // network callback) flips a flag and calls EventLoop.wakeUp(), which is
        // safe from any thread. onAboutToWait issues the request on the loop
        // thread, for every open window.
        val worker = Thread {
            workerWantsRedraw = true
            loop.wakeUp()
        }
        worker.isDaemon = true
        worker.start()
```

```kotlin
    private fun onKeyEvent(window: WindowId, event: WindowEvent.Key) {
        // Physical identity is layout-independent; the logical key is translated
        // from the active Unicode layout (null when no layout is available,
        // Key.Unidentified when its result is unrepresentable, Key.Dead for an
        // armed dead key), so games map physical positions for layout-independent
        // controls. Shortcuts are routed by the WindowId of the event: each key
        // acts on the window that received it, not on a fixed window.
        if (event.state != ButtonState.PRESSED || event.repeat) return
        when (event.physical) {
            PhysicalKey.Named(Scancode.F) -> toggleFullscreen(window)
            PhysicalKey.Named(Scancode.ESCAPE) -> {
                // Programmatic close: requestClose() asks the platform to
                // deliver CloseRequested, and the window is not closed until
                // close(). Issued here on the loop thread, for the window that
                // received the key.
                requestCloseWindow(window)
            }
            else -> Unit
        }
    }

    private fun requestCloseWindow(window: WindowId) {
        windows[window]?.requestClose()
    }
```

```kotlin
    override fun onAboutToWait(host: ApplicationHost) {
        // The secondary-thread request, issued here on the loop thread for
        // every open window.
        if (workerWantsRedraw) {
            workerWantsRedraw = false
            requestRedrawAll()
        }
```

## Focus and activation

Focus is delivered per window as `WindowEvent.Focused` and is native-driven:
there is no programmatic focus API, and `activateOnShow` only controls whether
showing a window also makes it key. Focus loss of the lock's owner window (the
game window here) releases the process-wide pointer lock, and focus return does
not relock automatically:

```kotlin
    private fun onFocusChanged(window: WindowId, focused: Boolean) {
        // Focus is per window and native-driven: there is no programmatic focus
        // API, and activateOnShow only controls whether showing makes the window
        // key. The pointer lock is process-wide with one owner (the game window
        // here): focus loss of the owner releases it, and focus return does not
        // relock automatically.
        if (!focused && window == gameId) {
            pointerLocked = false
        }
    }
```

## Pointer lock and raw motion

`Window.pointerLock` is nullable: `null` when the platform cannot lock the
pointer. AppKit allows one process-wide owner, and a second window's
`setLocked(true)` while the first owns the lock is denied. Raw deltas arrive
through `onDeviceEvent` as `DeviceEvent.RawPointerMotion`, not under a
`WindowId`: each delivered value sums the native events since the previous
drain, and the example integrates them into one process-wide camera offset
shared by every window's render. macOS Input Monitoring denial is reported as a
typed `RequestError.Platform` failure, not an exception:

```kotlin
        // Pointer lock is an optional capability: null when the platform has
        // none. It is process-wide state with one owner — the game window
        // here. Input Monitoring denial arrives as a typed
        // RequestError.Platform failure, not an exception.
        val lockResult = createdGame.pointerLock?.setLocked(true)
        pointerLocked = lockResult is RequestResult.Success
        if (lockResult is RequestResult.Failure && lockResult.error is RequestError.Platform) {
            println("pointer lock denied: ${lockResult.error.message}")
        }
```

```kotlin
    override fun onDeviceEvent(event: DeviceEvent) {
        when (event) {
            is DeviceEvent.RawPointerMotion -> {
                // Raw deltas arrive here, not under a WindowId: the lock has one
                // process-wide owner, so the deltas are integrated into one
                // process-wide camera offset, not into per-window state. Each
                // value sums the native events since the previous drain.
                if (pointerLocked) {
                    cameraX += event.dx
                    cameraY += event.dy
                }
            }
            else -> Unit
        }
    }
```

## Gamepads

Gamepads are available on macOS 13 and later only. `Capability.GAMEPAD` and a
non-null `ApplicationHost.gamepads()` follow that gate; pre-13 systems get
`false`/`null` and no native GameController factory is opened. There is no
silent pre-13 fallback.

A connected pad emits `DeviceEvent.GamepadConnected` followed by a complete
initial button/axis snapshot — neutral values included — during the first loop
turns. These are snapshot notifications, not physical transitions during
launch: a fully mapped standard pad reports 17 buttons and 6 axes, and
`gamepads()` already lists its `GamepadInfo` (with recognized button/axis
counts) during `onStart`. Standard controls are mapped from the actual
GameController element names: A/B/X/Y become SOUTH/EAST/WEST/NORTH, shoulders
become bumpers, stick clicks become LEFT/RIGHT_STICK, triggers produce both a
digital button and an analog axis (clamped to `0.0..1.0`), Menu/Options/Home
become START/SELECT/HOME, the dpad becomes four digital buttons (up=+Y,
down=-Y, left=-X, right=+X, with a 0.5 press threshold), and the thumbsticks
become four axes with Y positive up, clamped to `-1.0..1.0`. Unknown,
ambiguous, changed-alias, kind-mismatched or non-finite inputs are ignored
without changing the recognized counts.

Portable `GamepadId`s are allocated by the backend, never derived from the
native identity: a reconnect gets a fresh id and a fresh snapshot, a
disconnect emits exactly one `GamepadDisconnected`, removes the info and drops
late input. Native callbacks only append detached events to a lock-protected
FIFO and wake the loop (so `ControlFlow.Wait` and `WaitUntil` both wake);
delivery happens on the loop thread after pointer events, preserving per-source
FIFO and button press/release pairs, with duplicate samples suppressed. At
teardown the gamepad observations and then the session close before window
teardown, so no synthetic disconnect storm occurs and no callback arrives after
`onExit`.

Rumble is intentionally not implemented: `GamepadSource.setRumble` returns
`RequestError.Unsupported` while the source is active and `RequestError.Invalid`
after close, and makes no haptics calls. Real-hardware validation is manual
opt-in (`KADRE_APPKIT_GAMEPAD_HARDWARE=1`, see Verification); the fake-native
tests do not prove hardware behavior, and the stick/dpad sign conventions follow
the documented GameController positive-up/positive-right axes.

## Fullscreen

The F shortcut is routed by the `WindowId` of the key event — it toggles the
window that received the key — and fullscreen state is tracked per window.
`toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN)` is true on macOS 26 and
later only; `FullscreenMode.Exclusive` is honoured there and reports
`RequestError.Unsupported` on earlier systems. `FullscreenMode.Borderless` is
available wherever a window is, but requires `resizable = true` and
`visible = true`. Exit with `setFullscreen(null)` before switching modes: a
direct Borderless <-> Exclusive switch is refused with `RequestError.Invalid`:

```kotlin
    private fun toggleFullscreen(window: WindowId) {
        val chrome = windows[window]?.chrome ?: return
        // Exclusive fullscreen is honoured on macOS 26+ only, when the toolkit
        // reports the capability; Borderless is available wherever a window is.
        if (toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN)) {
            println("exclusive fullscreen is available on this system")
        }
        // Per-window fullscreen state: exit with setFullscreen(null) before
        // switching modes; a direct Borderless <-> Exclusive switch is refused
        // with RequestError.Invalid.
        val request = if (window in fullscreenWindows) null else FullscreenMode.Borderless
        val result = chrome.setFullscreen(request)
        if (result is RequestResult.Success) {
            if (request == null) {
                fullscreenWindows.remove(window)
            } else {
                fullscreenWindows.add(window)
            }
        }
    }
```

## Frame pacing and redraw

`ControlFlow.WaitUntil` is an absolute deadline in the `ApplicationHost.now()`
scale, not a duration relative to it; a deadline at or before `now()` yields a
non-blocking catch-up turn. Derive every target from one origin — the
`origin + frameIndex * frameBudget` formula — instead of `now() + budget` each
frame, so late frames do not accumulate drift. kadre owns waiting and event
delivery only; vsync, presentation and drawable acquisition remain
renderer-owned. `WindowEvent.RedrawRequested` originates only from
`Window.requestRedraw()` and is coalesced to at most one per window per turn;
the example drives the next frame of every open window from `onAboutToWait`, and
each window renders from its own per-window state when its `RedrawRequested`
arrives. While suspended, do not render from the `onAboutToWait` that follows
`onSuspended`, nor from later turns, until `onResumed` arrives:

```kotlin
        if (!suspended) {
            // Drive the next frame of every open window: RedrawRequested
            // originates only from Window.requestRedraw() and is coalesced per
            // window per turn. Each window then renders from its own
            // per-window state when its RedrawRequested arrives.
            requestRedrawAll()
        }

        // Frame pacing (application-wide): WaitUntil is an absolute deadline in
        // the ApplicationHost.now() scale, not a relative duration. Derive every
        // target from one origin so late frames do not accumulate drift.
        frameIndex += 1
        host.controlFlow = ControlFlow.WaitUntil(frameOrigin + frameBudget * frameIndex)
    }

    // Ask a redraw for every open window; each request is coalesced per window
    // and per turn.
    private fun requestRedrawAll() {
        for (window in windows.values) {
            window.requestRedraw()
        }
    }
```

```kotlin
    private fun render(window: WindowId) {
        // No rendering while suspended: not from the onAboutToWait that follows
        // onSuspended, nor from later turns, until onResumed arrives.
        if (suspended) return
        // Per-window renderer state: this window renders with its own layer and
        // its own drawable size, read under its own WindowId.
        val layer = metalLayers[window] ?: return
        val size = drawableSizes[window] ?: return
        drawFrame(window, layer, size)
    }
```

The `drawFrame` function in the snippet only prints the per-window inputs. No scenario
in this repository acquires a Metal drawable, draws or presents a frame. The backend's
waiting and redraw delivery are covered by the cited scenarios, but drawable acquisition,
presentation, vsync/frame pacing and device-loss handling remain renderer-owned consumer
validation work; this guide does not claim end-to-end Metal validation.

## Suspend and resume

`Application.onSuspended` and `Application.onResumed` are delivered on the main
thread, in FIFO order and de-duplicated; the suspended state is
`hidden || occluded`. On suspend, the application-wide flag stops rendering for
every window and the consumer pauses its own rendering work; the native layer
and drawable size stay valid across suspend/resume on AppKit, so they are kept —
swapchain resources are released on `SurfaceEvent.Lost` and on final teardown
(`onExit`), not on suspend:

```kotlin
    override fun onSuspended(host: ApplicationHost) {
        // Pause rendering: no rendering from the onAboutToWait that follows
        // this call, nor from later turns, until onResumed. The flag is
        // application-wide, so it gates every window's render, and the consumer
        // pauses its own rendering work. The native layer and drawable size
        // stay valid across suspend/resume on AppKit, so the per-window maps
        // are kept; swapchain resources are released on SurfaceEvent.Lost and
        // on final teardown (onExit), not on suspend.
        suspended = true
    }

    override fun onResumed(host: ApplicationHost) {
        // Rendering may resume: nothing was released on suspend — the
        // per-window layer and size stayed valid — so only the application-wide
        // flag is cleared and every window renders again from its own state.
        suspended = false
    }
```

## Delivery guarantees and failure paths

The portable guarantees stay as documented on the `Application` callbacks. The
following qualifiers are AppKit-scoped; they are the ones written in the KDoc of
`Application.onSuspended`, `Application.onResumed`, `Application.onExit`,
`WindowEvent.RedrawRequested` and `EventLoop.wakeUp`:

- A suspend edge whose native notification races loop teardown may be dropped:
  the suspended state is not guaranteed to be observed when the loop is already
  exiting.
- Pending suspend/resume edges are delivered FIFO before `onExit` unless
  delivery itself fails or the loop never started: no edge is delivered before a
  failed start, and edges still queued after the final drain are discarded.
- Final window and surface callbacks are delivered before `onExit` on every
  unwind path where delivery itself does not throw; a throwing delivery drops
  residual events, and anything still queued after the final drain is dropped
  rather than dispatched late.
- A redraw request pending on a window that is closed before the next turn is
  discarded.
- A wake that arrives after the loop has been closed or has begun exiting
  dispatches nothing.

## Current limits

The current AppKit backend cannot express the following. They are limits of the
backend, documented rather than hidden:

1. No programmatic focus API on `WindowChrome`.
2. No per-window raw pointer motion: `DeviceEvent.RawPointerMotion` carries no
   `WindowId`, because the lock has one process-wide owner.
3. External surface adoption (`ApplicationHost.createWindow` with an
   `ExternalSurface` target) always reports `RequestError.Unsupported`.
4. Text input is commit-only: `WindowEvent.Text` carries immediate native-string
   commits only from the focused view's `NSTextInputClient` `insertText:` callback
   (NSString and NSAttributedString, copied immediately, UTF-16 ranges included),
   never from raw `NSEvent` responder strings, plus at most one deferred newline `Text`
   per outermost interpretation chain after normal completion when Return is interpreted
   as only `insertNewline:` with no `insertText:` commit anywhere in that chain. Inner
   frames never emit the fallback. Marked (IME) text is tracked per window but never
   emitted, an eligible non-Command keyDown is interpreted exactly once after its `Key`
   event, and focus loss or close cancels the composition without a stale commit or
   replay. Inline marked-text display, per-character candidate geometry and real
   input-source dead-key/IME validation remain manual/out of scope and are not claimed
   from synthetic events. Logical key translation is described above; it does not
   provide marked-text display or IME composition events.
5. Cursor warping (`CursorControl.setPosition`) reports
   `RequestError.Unsupported`.
6. No display-link or vsync-driven redraw: `WindowEvent.RedrawRequested`
   originates only from `Window.requestRedraw()`.
7. Display geometry is sampled, not streamed: `Monitor.bounds` reflects the last query,
   there is no hotplug notification, and multi-monitor placement is validated with fake
   sources only, not on real two-display or Retina hardware.
8. Gamepad rumble (`GamepadSource.setRumble`) reports `RequestError.Unsupported` while the
   source is active and `RequestError.Invalid` after close; no haptics calls are made.
   Gamepad support itself requires macOS 13+, and hardware validation is manual opt-in
   (`KADRE_APPKIT_GAMEPAD_HARDWARE=1`), not claimed from the fake-native tests.
9. A non-empty `WindowAttributes.appId` reports `RequestError.Unsupported` at
   creation, before any native resource is created: AppKit has no application
   identity to set on an `NSWindow`. The empty default is accepted, and
   `activateOnShow` stays honoured as described above.

## Verification

Real Gradle tasks only; the docs task name was confirmed with
`./gradlew :docs:tasks --all`:

```bash
# AppKit verification entry point: forks the conformance driver and the native
# scenarios on the process main thread with -XstartOnFirstThread.
./gradlew :kadre-appkit:test

# Fast lane for every module, including :kadre-appkit:test.
./gradlew jvmCheck

# Full verification, including the ABI validation.
./gradlew check

# The published ABI dumps must stay unchanged by documentation work.
./gradlew :kadre:checkKotlinAbi :kadre-appkit:checkKotlinAbi

# The docs pipeline: Dokka output embedded into the MkDocs site.
./gradlew :docs:embedDokkaIntoMkDocs
```

Behavioral acceptance remains the existing native scenarios, cited by name:
`multi-window`, `waituntil-deadline-wake`, `programmatic-request-thread` and
`surface-loss`, plus the suspend/resume and pointer-lock drivers. They run under
`:kadre-appkit:test` on a macOS host.

Logical-key behavior is covered by `AppKitLogicalKeyMappingTest` and
`AppKitLogicalKeyLayoutsTest` with fake layouts, and by
`AppKitLogicalKeyLoopScenarioTest`, which runs the real loop with fake layouts and
never selects or modifies a real input source. `AppKitWindowInputTest` covers Cmd-Q
routing and modifier cases. The `multi-window` native scenario also checks terminate
fan-out, Cmd-Q fan-out using a keycode computed read-only from the current layout
(`computeCommandQKeyCode`), and per-window `performClose` routing.

`AppKitTextInputScenarioTest` covers synthetic `NSTextInputClient` callbacks,
focus/close cancellation and deferred newline behavior. Its `MANUAL-OPT-IN` marker is
explicit: real input-source dead keys and IME candidate selection are not validated by
that scenario.

Gamepad behavior is accepted by the fake-native unit tests plus the forked
`AppKitGamepadLoopProcessTest` scenarios (`wiring`, `gate-pre13`, `wait-wake`,
`waituntil-wake`); real-hardware validation is the manual opt-in
`AppKitGamepadHardwareScenarioTest` (`KADRE_APPKIT_GAMEPAD_HARDWARE=1`), which prints
what the backend observes for a human to compare with physical presses and never claims
proof from fakes.

Metal drawable acquisition, drawing, presentation, vsync and device loss are not covered
by these tests; the guide snippet only prints frame inputs. Real Metal and hardware input
validation remain separate consumer/manual follow-ups.

## The complete snippet

The whole compiled file, of which every `kotlin` block above is an excerpt:

```kotlin
/*
AppKit consumer guide snippet.

Single source of truth for the `kotlin` code blocks of docs/docs/appkit-guide.md
and docs/docs/appkit-guide.fr.md: every block in those pages is a verbatim
excerpt of this file, and one block is the whole file. This file compiles
against the real public API with warnings as errors. It is documentation, not a
test: no Gradle task, scenario or driver runs it.

Consumer build setup (Kotlin DSL), quoted verbatim by the guide:

repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}

dependencies {
    implementation("org.graphiks:kadre-appkit:1.0.0-SNAPSHOT")
}

The snapshots repository is snapshots-only and is required because the kffi
1.0.0-SNAPSHOT runtime dependencies (org.graphiks.kffi:objc and
org.graphiks.kffi:posix) resolve there; a release line needs a released kffi
first. Start the JVM with -XstartOnFirstThread (AppKit gates window creation on
the process main thread) and --enable-native-access=ALL-UNNAMED (the kffi
bindings go through the FFM API).
*/
package org.graphiks.kadre.appkit.guide

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Toolkit
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.appkit.AppKitToolkit

/**
 * Entry point of the guide example. `runBlocking` must run on the process main
 * thread, which is why the JVM starts with `-XstartOnFirstThread`. At most one
 * AppKit event loop may be active per process: nested or concurrent
 * `runBlocking` calls are refused. `runBlocking` releases the active-loop guard
 * when it returns, so a sequential run with a NEW loop may follow; the `finally`
 * here only closes this loop, and a closed loop cannot run again.
 */
fun main() {
    val toolkit = AppKitToolkit()
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(GuideApplication(toolkit, loop))
    } finally {
        loop.close()
    }
}

/**
 * The guide's complete example: a game window that activates on show and a
 * debug window shown without activation. Every event is routed by its
 * [WindowId], and every per-window piece of state — registry entry, renderer
 * layer, drawable size, fullscreen flag — is keyed by that id, so one window's
 * events never touch another window's state. Also demonstrates pointer lock,
 * frame pacing and the secondary-thread request pattern.
 */
private class GuideApplication(
    private val toolkit: Toolkit,
    private val loop: EventLoop,
) : Application {

    // Per-window state, keyed by WindowId: each open window keeps its own
    // registry entry, renderer layer, drawable size and fullscreen flag, so a
    // Created, Resized, Lost, key or close event only ever touches the entry
    // of the window it belongs to.
    private val windows = mutableMapOf<WindowId, Window>()
    private val metalLayers = mutableMapOf<WindowId, NativeSurface.MetalLayer>()
    private val drawableSizes = mutableMapOf<WindowId, PhysicalSize>()
    private val fullscreenWindows = mutableSetOf<WindowId>()

    // Role marker: which id is the game window (the pointer-lock owner and the
    // window whose close exits the application).
    private var gameId: WindowId? = null

    // Application-wide state: one suspend flag and one pacing origin/index
    // shared by every window of the application.
    private var suspended = false
    private var frameOrigin: Duration = Duration.ZERO
    private var frameIndex = 0
    private val frameBudget = 16.milliseconds

    // Process-wide state: the pointer lock has one owner per process (the game
    // window here), and the raw motion stream carries no WindowId, so its
    // deltas are integrated into one camera offset shared by every render.
    private var pointerLocked = false
    private var cameraX = 0.0
    private var cameraY = 0.0

    // Secondary-thread request pattern: the worker only flips this flag and
    // wakes the loop; the request itself is issued on the loop thread.
    @Volatile private var workerWantsRedraw = false

    override fun onStart(host: ApplicationHost) {
        frameOrigin = host.now()

        // The game window activates on show; the debug window is shown without
        // being made key. Both are resizable and visible, which Borderless
        // fullscreen requires.
        val gameResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide game",
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
        )
        val createdGame = gameResult.getOrNull()
        if (createdGame == null) {
            host.exit()
            return
        }
        gameId = createdGame.id
        windows[createdGame.id] = createdGame

        val debugResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide debug",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = false,
            ),
        )
        val createdDebug = debugResult.getOrNull()
        if (createdDebug == null) {
            host.exit()
            return
        }
        windows[createdDebug.id] = createdDebug

        // Display geometry: Monitor.bounds is the full display bounds in the same global,
        // primary-relative, top-left logical point space that WindowChrome.setPosition
        // consumes, so a debug window can be placed inside a secondary display. bounds is
        // null when the backend cannot honestly provide that space; never substitute a
        // fabricated (0, 0) origin.
        val topology = host.displays()
        if (topology != null) {
            val secondaryBounds = topology.monitors()
                .firstOrNull { it !== topology.primary }
                ?.bounds
            if (secondaryBounds != null) {
                val target = LogicalPosition(
                    secondaryBounds.origin.x + 24.0,
                    secondaryBounds.origin.y + 32.0,
                )
                createdDebug.chrome?.setPosition(target)
            }
        }

        // Pointer lock is an optional capability: null when the platform has
        // none. It is process-wide state with one owner — the game window
        // here. Input Monitoring denial arrives as a typed
        // RequestError.Platform failure, not an exception.
        val lockResult = createdGame.pointerLock?.setLocked(true)
        pointerLocked = lockResult is RequestResult.Success
        if (lockResult is RequestResult.Failure && lockResult.error is RequestError.Platform) {
            println("pointer lock denied: ${lockResult.error.message}")
        }

        // Secondary-thread request pattern: off-thread requestRedraw and
        // requestClose calls throw, so a worker thread (an asset loader, a
        // network callback) flips a flag and calls EventLoop.wakeUp(), which is
        // safe from any thread. onAboutToWait issues the request on the loop
        // thread, for every open window.
        val worker = Thread {
            workerWantsRedraw = true
            loop.wakeUp()
        }
        worker.isDaemon = true
        worker.start()
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        // Every event arrives under its own WindowId: route per window, never
        // per application, and keep each window's state under its own id.
        when (event) {
            is WindowEvent.Surface -> onSurfaceEvent(window, event.event)
            WindowEvent.RedrawRequested -> render(window)
            WindowEvent.CloseRequested -> closeWindow(window)
            is WindowEvent.Focused -> onFocusChanged(window, event.focused)
            is WindowEvent.Key -> onKeyEvent(window, event)
            else -> Unit
        }
    }

    private fun onSurfaceEvent(window: WindowId, event: SurfaceEvent) {
        // Per-window renderer state: each event updates only the entry of the
        // window it arrives under.
        when (event) {
            is SurfaceEvent.Created -> {
                // Renderer responsibility: build the swapchain of THIS window
                // from its native handle and its drawable size.
                val surface = event.surface
                if (surface is NativeSurface.MetalLayer) {
                    metalLayers[window] = surface
                }
                drawableSizes[window] = event.sizePx
            }
            is SurfaceEvent.Resized -> {
                // Renderer responsibility: resize the swapchain of THIS window
                // to its new drawable size. AppKit keeps the same CAMetalLayer
                // across resizes, so the handle is not replaced.
                drawableSizes[window] = event.sizePx
            }
            SurfaceEvent.Lost -> {
                // Renderer responsibility: release the swapchain of THIS window
                // only. From this callback on, that window's surface.current
                // reads null and the loss is terminal for it; the other window
                // keeps its own state and keeps rendering.
                metalLayers.remove(window)
                drawableSizes.remove(window)
                fullscreenWindows.remove(window)
            }
        }
    }

    private fun onFocusChanged(window: WindowId, focused: Boolean) {
        // Focus is per window and native-driven: there is no programmatic focus
        // API, and activateOnShow only controls whether showing makes the window
        // key. The pointer lock is process-wide with one owner (the game window
        // here): focus loss of the owner releases it, and focus return does not
        // relock automatically.
        if (!focused && window == gameId) {
            pointerLocked = false
        }
    }

    private fun onKeyEvent(window: WindowId, event: WindowEvent.Key) {
        // Physical identity is layout-independent; the logical key is translated
        // from the active Unicode layout (null when no layout is available,
        // Key.Unidentified when its result is unrepresentable, Key.Dead for an
        // armed dead key), so games map physical positions for layout-independent
        // controls. Shortcuts are routed by the WindowId of the event: each key
        // acts on the window that received it, not on a fixed window.
        if (event.state != ButtonState.PRESSED || event.repeat) return
        when (event.physical) {
            PhysicalKey.Named(Scancode.F) -> toggleFullscreen(window)
            PhysicalKey.Named(Scancode.ESCAPE) -> {
                // Programmatic close: requestClose() asks the platform to
                // deliver CloseRequested, and the window is not closed until
                // close(). Issued here on the loop thread, for the window that
                // received the key.
                requestCloseWindow(window)
            }
            else -> Unit
        }
    }

    private fun requestCloseWindow(window: WindowId) {
        windows[window]?.requestClose()
    }

    private fun closeWindow(window: WindowId) {
        // CloseRequested asks; the window is not closed until close(), which is
        // idempotent and must run on the loop thread. The window leaves the
        // registry here; its per-window renderer state is dropped when its
        // SurfaceEvent.Lost arrives.
        windows.remove(window)?.close()
    }

    private fun toggleFullscreen(window: WindowId) {
        val chrome = windows[window]?.chrome ?: return
        // Exclusive fullscreen is honoured on macOS 26+ only, when the toolkit
        // reports the capability; Borderless is available wherever a window is.
        if (toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN)) {
            println("exclusive fullscreen is available on this system")
        }
        // Per-window fullscreen state: exit with setFullscreen(null) before
        // switching modes; a direct Borderless <-> Exclusive switch is refused
        // with RequestError.Invalid.
        val request = if (window in fullscreenWindows) null else FullscreenMode.Borderless
        val result = chrome.setFullscreen(request)
        if (result is RequestResult.Success) {
            if (request == null) {
                fullscreenWindows.remove(window)
            } else {
                fullscreenWindows.add(window)
            }
        }
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        when (event) {
            is DeviceEvent.RawPointerMotion -> {
                // Raw deltas arrive here, not under a WindowId: the lock has one
                // process-wide owner, so the deltas are integrated into one
                // process-wide camera offset, not into per-window state. Each
                // value sums the native events since the previous drain.
                if (pointerLocked) {
                    cameraX += event.dx
                    cameraY += event.dy
                }
            }
            else -> Unit
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        // The secondary-thread request, issued here on the loop thread for
        // every open window.
        if (workerWantsRedraw) {
            workerWantsRedraw = false
            requestRedrawAll()
        }

        // Exit once the game window is closed: host.window(id) returns null for
        // a closed window.
        val id = gameId
        if (id != null && host.window(id) == null) {
            host.exit()
            return
        }

        if (!suspended) {
            // Drive the next frame of every open window: RedrawRequested
            // originates only from Window.requestRedraw() and is coalesced per
            // window per turn. Each window then renders from its own
            // per-window state when its RedrawRequested arrives.
            requestRedrawAll()
        }

        // Frame pacing (application-wide): WaitUntil is an absolute deadline in
        // the ApplicationHost.now() scale, not a relative duration. Derive every
        // target from one origin so late frames do not accumulate drift.
        frameIndex += 1
        host.controlFlow = ControlFlow.WaitUntil(frameOrigin + frameBudget * frameIndex)
    }

    // Ask a redraw for every open window; each request is coalesced per window
    // and per turn.
    private fun requestRedrawAll() {
        for (window in windows.values) {
            window.requestRedraw()
        }
    }

    private fun render(window: WindowId) {
        // No rendering while suspended: not from the onAboutToWait that follows
        // onSuspended, nor from later turns, until onResumed arrives.
        if (suspended) return
        // Per-window renderer state: this window renders with its own layer and
        // its own drawable size, read under its own WindowId.
        val layer = metalLayers[window] ?: return
        val size = drawableSizes[window] ?: return
        drawFrame(window, layer, size)
    }

    private fun drawFrame(window: WindowId, layer: NativeSurface.MetalLayer, size: PhysicalSize) {
        // The consumer's renderer lives here. This snippet only prints the
        // per-window inputs; it does not acquire a drawable, draw or present.
        // A real renderer must acquire the drawable from `layer`, draw at `size`,
        // apply the process-wide camera offset (`cameraX`, `cameraY`) built from
        // raw motion, then present. kadre owns waiting and event delivery only;
        // vsync, presentation, drawable acquisition and device-loss handling stay
        // renderer-owned and remain consumer validation work.
        println(
            "frame window=${window.raw} layer=${layer.layer.raw}" +
                " size=${size.width}x${size.height} camera=$cameraX,$cameraY",
        )
    }

    override fun onSuspended(host: ApplicationHost) {
        // Pause rendering: no rendering from the onAboutToWait that follows
        // this call, nor from later turns, until onResumed. The flag is
        // application-wide, so it gates every window's render, and the consumer
        // pauses its own rendering work. The native layer and drawable size
        // stay valid across suspend/resume on AppKit, so the per-window maps
        // are kept; swapchain resources are released on SurfaceEvent.Lost and
        // on final teardown (onExit), not on suspend.
        suspended = true
    }

    override fun onResumed(host: ApplicationHost) {
        // Rendering may resume: nothing was released on suspend — the
        // per-window layer and size stayed valid — so only the application-wide
        // flag is cleared and every window renders again from its own state.
        suspended = false
    }

    override fun onExit(host: ApplicationHost) {
        // Last callback: the final window and surface callbacks were delivered
        // before this runs, and no callback is dispatched once runBlocking
        // returns. Every per-window map is cleared here.
        windows.clear()
        metalLayers.clear()
        drawableSizes.clear()
        fullscreenWindows.clear()
    }
}
```
