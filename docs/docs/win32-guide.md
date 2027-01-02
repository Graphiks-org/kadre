# Win32 consumer guide

`kadre-win32` is the JVM backend for owned Windows HWND surfaces. It exposes
window chrome, display topology, keyboard, pointer, cursor, pointer-lock and
standard XInput gamepad contracts without selecting a rendering API.

This page describes the current consumer envelope. A claimed capability is not
a hardware certification: the limits below distinguish automated coverage from
manual device, layout, IME and monitor validation.

## Runtime and publication

Use JDK 25 on Windows and add the backend to a Kotlin DSL build:

```kotlin
repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}
```

```kotlin
dependencies {
    implementation("org.graphiks:kadre-win32:1.0.0-SNAPSHOT")
}
```

The snapshots repository is required while the transitive
`org.graphiks.kffi:win32` runtime resolves from the snapshot line. A release
needs a released KFFI first. Replace `1.0.0-SNAPSHOT` with the selected release
when consuming published releases.

Start Java with `--enable-native-access=ALL-UNNAMED`; KFFI uses the Foreign
Function and Memory API. Win32 does not use AppKit's `-XstartOnFirstThread`
flag. Create and run each event loop on the same thread. `anyThread=true` is
rejected, a nested run on an already running loop is rejected, and `close()` is
idempotent and wakes a loop blocked on another thread.

```kotlin
public fun main(): Unit {
    val toolkit = Win32Toolkit()
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(GuideApplication(toolkit))
    } finally {
        loop.close()
    }
}
```

## Capability matrix

`Win32Toolkit.supports` reports this exact set. Optional properties on `Window`
remain the authoritative API check; the enum is the diagnostic summary.

| Capability | Claimed | Consumer contract and current limit |
| --- | --- | --- |
| `WINDOW_CHROME` | Yes | Title, visibility, resizable state, decorations and stacking level on owned windows. |
| `WINDOW_POSITION` | Yes | Programmatic outer-frame positioning in logical coordinates. |
| `DECORATIONS` | Yes | Runtime decorated/resizable style updates with client-size preservation. |
| `DISPLAY_TOPOLOGY` | Yes | Read-only immutable monitors and video modes; initial monitors are available in `onStart`. `Monitor.bounds` is computed for single-scale topologies and remains `null` for mixed DPI; `Monitor.boundsPx` is filled for every topology, mixed DPI included, from the native physical rectangles. |
| `DISPLAY_HOTPLUG` | Yes | `DisplayEvent` delivery with fresh immutable snapshots and non-null process-local monitor IDs. Physical unplug/replug is not hardware-certified. |
| `KEYBOARD` | Yes | Scan-code physical identity and active-layout logical translation. AZERTY, AltGr and dead-key behavior is certified against a real Windows edit-field witness by an opt-in native scenario; a physical keyboard pass remains manual. |
| `POINTER` | Yes | Movement, buttons, entry/leave, drag capture and line/pixel scrolling. |
| `EXCLUSIVE_FULLSCREEN` | Yes | Exclusive entry and exit on the requested monitor and native mode: read-only resolution, refusal before any capture for unknown monitors and unavailable or ambiguous modes, restoration of the opening display mode, placement, styles, visibility and stacking on exit; incomplete cleanups stay owned and are retried by the loop before any new work. Exclusive creation requires a visible window and a direct borderless ↔ exclusive switch is refused. Real hardware certification runs through a separate opt-in native scenario. |
| `POINTER_LOCK` | Yes | Owner-scoped cursor confinement and foreground raw motion with focus/close restoration. Interactive certification is a separate explicit opt-in. |
| `CURSOR_ICON` | Yes | System cursor icons and visibility are independent per window. |
| `CURSOR_POSITION` | Yes | Physical virtual-screen positioning with clip preflight and exact position/clip readback. Real movement requires explicit opt-in; interactive pointer lock is separate. |
| `EXTERNAL_SURFACE` | **No** | Adoption of an existing HWND or other external surface reports `Unsupported`. |
| `GAMEPAD` | Yes | Standard XInput pads, initial snapshots, portable IDs and loop wakes. Rumble is unsupported; physical connection/reconnection is not hardware-certified. |
| `TOUCH` | **No** | Touch input is not delivered. |

`ALWAYS_ON_TOP` has native topmost readback. `ALWAYS_ON_BOTTOM` is applied as a
bottom Z-order request and checked only against remaining topmost state; the
backend does not read back a persistent bottom flag.

Borderless fullscreen has no separate enum value. It is implemented as a manual
transition over the current monitor bounds, preserving the HWND and surface and
restoring placement, styles, visibility and stacking. Win32 accepts hidden and
fixed-size windows for this borderless path. Exclusive fullscreen is wired to the real
KFFI services (display-mode lease and HWND presentation lease): a request resolves one
current monitor and one enumerated native mode from read-only samples, refuses unknown
monitors and unavailable or ambiguous modes before any capture, presents the owned HWND
over the chosen monitor, and restores the opening display mode, placement, styles,
visibility and stacking on exit. An incomplete cleanup stays owned and the loop retries
it before any new fullscreen work.

### Creation attributes that are not Win32 guarantees

- `visible` defaults to `false`; show a window only when its first frame is ready,
  or opt into `visible=true` and accept the possible initial flash.
- A non-empty `appId` reports `Unsupported` at creation, before any native
  resource is created.
- An explicit `activateOnShow = false` reports `Unsupported` at creation, before
  any native resource is created; the default `true` is accepted and showing a
  window keeps its default activation behavior.
- `surfaceRequirements` is currently not consumed by the Win32 backend.
- `createWindow(target, attributes)` for an external surface reports
  `Unsupported`.

## Multi-window state and redraw

Keep every per-window value keyed by `WindowId`: the window registry, native
surface, drawable size, renderer resources and fullscreen state. Never use the
HWND enumeration order or a list index as portable identity.

```kotlin
    override fun onStart(host: ApplicationHost) {
        println("pointer lock available: ${toolkit.supports(Capability.POINTER_LOCK)}")

        val game = host.createWindow(
            WindowAttributes(
                title = "kadre Win32 guide game",
                size = LogicalSize(640.0, 480.0),
                visible = true,
            ),
        ).getOrThrow()
        gameId = game.id
        windows[game.id] = game

        val debug = host.createWindow(
            WindowAttributes(
                title = "kadre Win32 guide debug",
                size = LogicalSize(320.0, 240.0),
                visible = true,
            ),
        ).getOrThrow()
        windows[debug.id] = debug
        debug.chrome?.setPosition(LogicalPosition(40.0, 40.0))?.getOrThrow()

        host.controlFlow = ControlFlow.Wait
    }
```

Route every callback by its `WindowId`. `SurfaceEvent.Created` publishes the
handle and initial drawable geometry, `Resized` replaces the drawable size, and
`Lost` invalidates resources built from the old handle.

```kotlin
    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        val ownedWindow = windows[window] ?: return
        when (event) {
            is WindowEvent.Surface -> when (val surfaceEvent = event.event) {
                is SurfaceEvent.Created -> {
                    surfaces[window] = surfaceEvent.surface
                    drawableSizes[window] = surfaceEvent.sizePx
                }

                is SurfaceEvent.Resized -> {
                    drawableSizes[window] = surfaceEvent.sizePx
                }

                SurfaceEvent.Lost -> {
                    surfaces.remove(window)
                    drawableSizes.remove(window)
                    windows.remove(window)
                    if (window == gameId) closeRequested = true
                }
            }

            WindowEvent.RedrawRequested -> render(window)

            WindowEvent.CloseRequested -> {
                if (window == gameId) closeRequested = true
                ownedWindow.close()
            }

            else -> Unit
        }
    }
```

`requestRedraw()` invalidates the owned HWND and wakes the loop. Win32 delivers
`WindowEvent.RedrawRequested` from native paint processing. Delivery is per
window and coalesced to at most one event per `WindowId` per turn: an A/A/B
burst produces one event for A and one for B, never a cross-routed or duplicate
batch. The same contract wakes `Wait` and wakes `WaitUntil` before a later
deadline.

```kotlin
    override fun onAboutToWait(host: ApplicationHost) {
        if (closeRequested) {
            host.exit()
            return
        }
        if (!suspended) {
            windows.values.toList().forEach(Window::requestRedraw)
        }
    }

    override fun onSuspended(host: ApplicationHost) {
        // Rendering while suspended is consumer policy on Win32, not backend suppression.
        suspended = true
    }

    override fun onResumed(host: ApplicationHost) {
        suspended = false
    }
```

Read `SurfaceHost.current` for every frame. `sizePx` is the drawable size in
physical pixels, `sizeLogical` is the logical size, and `scale` reports the
current DPI scale. Drawable acquisition, D3D12/Vulkan rendering, vsync,
presentation and GPU device-loss handling remain renderer-owned. The `render`
function in the compiled snippet is deliberately only a placeholder.

Closing is idempotent. Requests made through retained chrome, cursor or
pointer-lock controls after close report `RequestError.Invalid`; final surface
loss is delivered before `onExit`, and no window callback is delivered after
`onExit`.

## Suspend and resume

Win32 combines owned-HWND `WS_VISIBLE` and DWM `DWMWA_CLOAKED` state across the
whole application:

- `onSuspended` is delivered when no owned HWND is both visible and uncloaked.
- `onResumed` is delivered when at least one owned HWND becomes visible and
  uncloaked after suspension.
- The initial aggregate is sampled after `onStart`. Exactly one initial
  `onSuspended` is queued when no HWND qualifies; no synthetic initial or
  terminal `onResumed` is fabricated.
- Power notifications and intra-application focus are not inputs. Machine
  suspend is not treated as window occlusion.
- Actual edges are delivered FIFO on the event-loop thread. Terminal ordering is
  final window/surface losses, actual pending edges, then `onExit`.

Rendering while suspended is consumer policy. The backend does not suppress a
consumer's render call; the example gates its own placeholder renderer with the
application-wide `suspended` flag. Automated coverage uses owned HWND values and
simulated cloaking, not real power or cloaking transitions.

## Displays and input limits

Display snapshots and mode inventories are read-only. Canonical QDC/GDI identity
join and notification coalescing are covered with owned HWND values and simulated
notifications; physical monitor unplug/replug, unobserved ABA transitions and
mixed-DPI logical bounds are not certified, and mixed-DPI `Monitor.bounds`
remains `null`, while `Monitor.boundsPx` is still filled from the native physical
rectangles (real multi-monitor and mixed-DPI certification remains manual).

Keyboard text is committed through a per-window TSF receiver. Preedit is not
emitted as committed text, and composition is cancelled on focus loss or close.
Ctrl, Alt and Win shortcuts do not emit `Text`; accepted document writeback is
preserved, and printable right-Alt AltGr input remains allowed. Real modifier and
IME behavior, including candidate placement, remains manual validation. Logical key
translation uses the active layout; the opt-in `azerty-layout` scenario certifies the
AZERTY letter rows, the Shift+digit row, AltGr combinations and dead-key composition
against a real Windows edit-field witness under the session's fr-FR layout, with no
duplicated or lost letter; a physical keyboard pass remains manual.

Cursor icons and visibility are per window. `CursorControl.setPosition` accepts a
`PhysicalPosition` in global physical virtual-screen coordinates. Positions outside
the current clip are rejected before `SetCursorPos`; success requires exact position
readback and an unchanged clip, without releasing or rewriting pointer-lock
confinement. The reversible native scenario moves the cursor by one pixel and
restores its initial position in `finally`; it requires the separate
`KADRE_WIN32_CURSOR_POSITION_NATIVE=1` opt-in. Pointer lock is claimed, but its
interactive raw-input/confinement scenario requires the different
`KADRE_WIN32_POINTER_LOCK_INTERACTIVE=1` opt-in. Repositioning the cursor while a
pointer lock is active is certified by the separate `pointer-lock-cursor-reposition`
scenario, which needs both interactive opt-ins plus `KADRE_WIN32_CURSOR_POSITION_NATIVE=1`
because it moves the real cursor: in-clip warps read back exactly and keep the
confinement clip and lock ownership, an out-of-clip warp is refused before any native
write, and raw motion stays owned afterwards. Standard XInput mapping covers
16 buttons and 6 axes; non-standard subtypes are ignored, rumble is unsupported,
and physical gamepad connection/reconnection is not claimed as validated.

## Verification

Run the complete JVM and Win32 checks on Windows with the native gate enabled:

```bash
export KADRE_WIN32_INTEGRATION=1
unset KADRE_WIN32_POINTER_LOCK_INTERACTIVE
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
unset KADRE_WIN32_EXCLUSIVE_NATIVE
./gradlew :kadre-win32:check :kadre:jvmTest
```

The reversible cursor-position scenario is a separate explicit opt-in because it
moves the global cursor by one pixel. It restores the initial position in `finally`
and does not enable pointer lock:

```bash
export KADRE_WIN32_INTEGRATION=1
export KADRE_WIN32_CURSOR_POSITION_NATIVE=1
unset KADRE_WIN32_POINTER_LOCK_INTERACTIVE
./gradlew :kadre-win32:win32Cursor -Pwin32CursorScenario=cursor-position
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
```

The real D3D12 exclusive-fullscreen smoke scenario is a separate explicit opt-in because it
changes the target monitor's real display mode and restores it. It refuses an unknown monitor
and an unavailable mode before any capture, opens a real D3D12 swapchain on the owned HWND,
enters exclusive fullscreen on an unambiguous enumerated native mode, verifies the applied
display mode and the swapchain's DXGI output, resizes and presents the swapchain on the
exclusive monitor with a pixel-exact cleared-frame readback, exits, and proves the display
modes and window state return to the exact baseline, re-checked once more after the loop
exits:

```bash
export KADRE_WIN32_INTEGRATION=1
export KADRE_WIN32_EXCLUSIVE_NATIVE=1
unset KADRE_WIN32_POINTER_LOCK_INTERACTIVE
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
./gradlew :kadre-win32:win32ExclusiveD3D12 -Pwin32ExclusiveD3D12Scenario=exclusive-d3d12-roundtrip
unset KADRE_WIN32_EXCLUSIVE_NATIVE
```

Every step prints a `PROOF` line; the process exit code is non-zero when any check fails or
when the display modes differ from the baseline after the run. Routine runs never execute it.

The interactive pointer-lock scenarios take the foreground window and confine the
real cursor, then restore the initial foreground, cursor position, cursor handle and
clip. The reposition-under-lock scenario additionally moves the real cursor, so it
needs the positioning opt-in too:

```bash
export KADRE_WIN32_INTEGRATION=1
export KADRE_WIN32_POINTER_LOCK_INTERACTIVE=1
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
./gradlew :kadre-win32:win32PointerLock -Pwin32PointerLockScenario=pointer-lock-state

export KADRE_WIN32_CURSOR_POSITION_NATIVE=1
./gradlew :kadre-win32:win32PointerLock -Pwin32PointerLockScenario=pointer-lock-cursor-reposition
unset KADRE_WIN32_POINTER_LOCK_INTERACTIVE
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
```

Run one public consumer scenario at a time:

```bash
./gradlew :kadre-win32:win32Conformance -Pwin32ConformanceScenario=poll-redraw
./gradlew :kadre-win32:win32Conformance -Pwin32ConformanceScenario=wait-redraw
./gradlew :kadre-win32:win32Conformance -Pwin32ConformanceScenario=waituntil-redraw
```

Each consumer scenario runs in a fresh process with bounded waiting, output draining
and verified reaping. It uses two owned visible HWND values and closes them before
exit. It does not apply or restore a display mode, activate real exclusive
fullscreen, change machine power/cloaking state, unplug a monitor or operate a
physical gamepad.

The application code blocks on this page are verbatim excerpts of
`kadre-win32/src/test/kotlin/org/graphiks/kadre/win32/guide/Win32ConsumerGuideSnippet.kt`,
which compiles against the public API with warnings as errors.
