# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [Unreleased]

### Changed
- Creation-attribute policy is now explicit on the AppKit, Win32 and Wayland backends instead of
  silently ignored. Wayland keeps applying a non-empty `WindowAttributes.appId`
  as the toplevel `app_id`, and AppKit keeps honoring `activateOnShow = false`.
  Win32 and Wayland now refuse an explicit `activateOnShow = false`, and AppKit
  now refuses a non-empty `appId` (Win32 already did): each refusal is a
  `RequestError.Unsupported` reported at creation, before any native resource is
  created. The defaults — empty `appId`, `activateOnShow = true` — are accepted
  everywhere. The deterministic headless backend accepts every attribute and is
  outside this decision. No public signature or capability enumeration changes.
- `WindowAttributes` gains an `activateOnShow` property, so its constructor,
  `copy` and component (`component11`) signatures change; existing binaries are
  incompatible and must be recompiled against the new ABI.
- Surface lifecycle documentation now distinguishes drawable geometry changes
  from native handle replacement. AppKit keeps the same `CAMetalLayer` across
  fullscreen and monitor changes, and GPU device loss belongs to the rendering
  API unless the window backend can observe it.
- Kotlin 2.4.0 -> 2.5.0, and Native targets now publish as a single Kotlin
  archive (`.kar`) attached to the root publication instead of one directory
  of files per target.
- Gradle 9.5.0 -> 9.6.1
- `kadre-appkit` now builds against the `kffi` 1.0.0 snapshot and uses its typed
  Objective-C bindings (`CAMetalLayer`, `allocate`, `release`) instead of raw
  `msgSend` calls and a manual `CAMetalLayer` class lookup, and asks
  `DarwinProcess.isMainThread()` instead of resolving `pthread_main_np` itself.
- Kotlin compilations now fail on warnings, and the public API must be declared
  explicitly (`explicitApi`).
- JVM tests run on JUnit 5, enabling parameterized tests and timeouts.
- Added blocking pull request policy checks aligned with `CONTRIBUTING.md`.
- Replaced starter-oriented project documentation with `kadre` library guidance.
- Reframed the published site and support content around the `:kadre` module and
  `org.graphiks:kadre` coordinates.
- `:kadre-appkit` is published alongside `:kadre` through one Maven Central
  convention, so every module of the build carries the same coordinates, POM
  metadata and signing setup. `:kadre` keeps the metadata it already published.
- `:kadre-evdev` is published through the same convention as
  `org.graphiks:kadre-evdev`, so the Linux keycode vocabulary resolves from
  Maven Central like the core and the AppKit backend.
- Snapshot dependencies are re-validated against the repositories at every
  build (`cacheChangingModulesFor(0)`), so a `kffi` snapshot published by a
  merge on `master` is picked up by the next kadre build without
  `--refresh-dependencies`.
- Frame pacing contract documented in KDoc only: `ControlFlow.WaitUntil` deadlines are absolute
  instants in the `ApplicationHost.now()` monotonic scale, not relative durations, and a past
  deadline yields a non-blocking catch-up turn. `WindowEvent.RedrawRequested` is per-window,
  coalesced per turn, and on AppKit produced by `Window.requestRedraw()` rather than native
  display/vsync callbacks. The kadre/renderer boundary is explicit: kadre waits and dispatches;
  vsync, presentation and drawable acquisition remain renderer-owned, and consumer cadence should
  schedule absolute targets (`origin + frameIndex * frameBudget`). Suspend-turn rendering
  responsibility and teardown silence are documented on `Application`. No production behavior,
  public helper, display link or ABI change.

### Added
- The Win32 backend adds an opt-in real-input AZERTY certification scenario
  (`azerty-layout`, gated by `KADRE_WIN32_INTEGRATION=1` and the explicit
  `KADRE_WIN32_AZERTY_NATIVE=1`). The scenario refuses to run unless the owner thread
  layout is fr-FR, injects physical scan codes through SendInput into a visible kadre
  window and into a real Windows Edit witness field, and requires the committed text
  and the logical keys to match the witness exactly for the AZERTY letter rows, the
  Shift+digit row, AltGr combinations and dead-key composition, with no duplicated or
  lost letter. A held key must be released on real focus loss, a sentinel tap afterwards
  must commit exactly one letter, and the scenario restores the initial foreground
  window before exiting. Routine runs and CI never execute it.
- `Monitor` gains an additive `boundsPx: PhysicalBounds?` property (with the new
  `PhysicalBounds` core geometry type) reporting the full display bounds in the global
  physical pixel space: primary-relative top-left origin, y growing down, exact native
  pixel size. Win32 fills it for every topology, mixed DPI included, because native
  monitor rectangles are already physical pixels; AppKit derives it from the exact
  logical bounds only when every display shares one scale and keeps it `null` in
  mixed-scale topologies rather than fabricating an origin; Wayland and the headless
  backend keep it `null` (integer-only `wl_output.scale` cannot yield an honest
  physical origin under fractional scaling). `MonitorSnapshot` equality and `hashCode`
  cover the property through a new secondary constructor; no existing signature
  changes and `Monitor.bounds` keeps its logical contract.
- The Win32 backend adds an opt-in real D3D12 exclusive-fullscreen smoke scenario
  (`win32ExclusiveD3D12`, gated by `KADRE_WIN32_INTEGRATION=1` and the explicit
  `KADRE_WIN32_EXCLUSIVE_NATIVE=1`). The scenario refuses an unknown monitor and an
  unavailable mode before any capture, opens a real D3D12 swapchain on the owned HWND,
  enters exclusive fullscreen on an unambiguous enumerated native mode chosen from the
  native mode inventory, verifies the applied display mode and the swapchain's DXGI
  output, resizes and presents the swapchain on the exclusive monitor with a
  pixel-exact cleared-frame readback, exits, and proves the display modes and window
  state return to the exact baseline, re-checked once more after the loop exits. Every
  step prints a PROOF line and the process exit code is non-zero on any failure or on
  any baseline divergence. Routine runs never execute it.
- The Win32 backend wires exclusive fullscreen to KFFI's real display-mode and
  window-presentation services and claims `Capability.EXCLUSIVE_FULLSCREEN`.
  A `FullscreenMode.Exclusive` request resolves one current monitor and one
  enumerated native mode from read-only samples, refuses unknown monitors and
  unavailable or ambiguous modes before any capture, presents the owned HWND
  over the chosen monitor, and restores the opening display mode, placement,
  frame styles, visibility and stacking on exit. A partial entry or exit keeps
  every unrestored lease owned, and the event loop retries that cleanup before
  any new fullscreen work. Creation with an exclusive request still requires a
  visible window, and a direct borderless ↔ exclusive switch is refused with
  `RequestError.Invalid`. Routine automated coverage uses injected fakes and
  read-only guards; real exclusive apply/restore on physical hardware is
  exercised by a dedicated opt-in native scenario, so the routine suite never
  changes display modes. No public ABI change is introduced.
- The Win32 consumer guide and capability matrix document publication, owner-thread
  confinement, multi-window state routing, redraw/wake guarantees, suspend/resume
  and manual hardware limits. Process-isolated conformance covers A/A/B redraw
  coalescing under `Poll`, `Wait` and `WaitUntil`, and `windows-latest` runs the
  Win32 checks on JDK 25. No public ABI change is introduced.
- The Win32 backend delivers `Application.onSuspended` and `Application.onResumed`
  from owned-HWND visibility and DWM cloaking. The application is suspended when
  no owned HWND is both visible and uncloaked, with the initial aggregate sampled
  after `onStart`; one visible uncloaked HWND resumes it. Actual edges are
  delivered FIFO on the event-loop thread, with terminal pending edges ordered
  after final surface losses and before `onExit`. Power notifications and
  intra-application focus are deliberately excluded, so machine suspend is not
  treated as window occlusion. Automated coverage uses owned HWND and simulated
  cloaking, not real power or cloaking transitions. No public ABI change is
  introduced.
- The Win32 backend publishes immutable display topologies with non-null,
  process-unique `MonitorId` values and delivers `DisplayEvent.Added`,
  `Changed` and `Removed` through `Capability.DISPLAY_HOTPLUG`. Initial
  monitors form the baseline visible during `onStart`, without synthetic
  additions. Canonical QDC `monitorDevicePath` values joined to GDI device names
  correlate presence, never `HMONITOR`, friendly names or enumeration order. An
  owned hidden HWND copies arrival/removal payloads; consecutive notifications
  are coalesced before one loop-thread sample, and the final topology is
  published before application delivery. Retired presences receive a fresh ID
  on reappearance even when the path and portable values are unchanged. A
  coherent zero inventory publishes an empty topology. Additions and changes
  follow current enumeration order, removals follow previous order, identical
  samples are suppressed, and clone, duplicate, missing or ambiguous reads
  retain the last good topology. Earlier topologies never mutate, and close
  drops pending display events without synthetic removals. Unobserved ABA
  transitions between native calls cannot be excluded; physical unplug/replug
  is not hardware-certified. `Monitor.bounds` is computed from the complete
  native rectangles for single-scale topologies, with a primary-relative origin
  and exact fractional logical sizes. Mixed-DPI topologies keep `null` bounds
  rather than fabricating a global origin. No public ABI change is introduced.
- The Win32 backend exposes standard XInput gamepads through
  `Capability.GAMEPAD` and a non-null `ApplicationHost.gamepads()` during
  `onStart`. Initial pads are visible there; each `Connected` is followed by
  the complete recognized button/axis snapshot in stable enum order. Native
  callbacks append detached events to a locked FIFO and wake `Wait` and
  `WaitUntil`; loop-thread folding suppresses equal samples, drops late events
  and allocates fresh portable IDs after observed reconnections. A fully mapped
  standard pad reports 16 buttons and 6 axes, with `name = null` and no invented
  `HOME`. Trigger buttons use the XInput threshold 30 and also produce analog
  axes; stick deadzones are 7849 and 8689 before endpoint normalization.
  Non-standard subtypes are ignored and rumble returns `Unsupported`. Physical
  connection/reconnection and rumble remain hardware validation items, and a
  replacement between two native polls can remain invisible. No public ABI
  change is introduced.
- The Win32 backend fills `WindowEvent.Key.logical` from the active keyboard
  layout using the `ToUnicodeEx` translation copied by kffi before
  `TranslateMessage`. Physical identity and committed TSF text remain
  independent. Printable single-UTF-16-unit translations become
  `Key.Character`, editing and function keys use `Key.Named`, and dead keys use
  `Key.Dead` without advancing composition. Modifier/toggle transitions and
  unmatched releases expose `null`; unrepresentable translations expose
  `Key.Unidentified`. Releases and focus-loss releases reuse the press value.
  The current KFFI snapshot does not provide a standalone dead-key accent, so
  it is `null`. Real AZERTY/AltGr and dead-key hardware validation remains
  manual, and there is no public ABI change.
- The AppKit backend fills `WindowEvent.Key.logical` from the active Unicode
  keyboard layout through kffi/`UCKeyTranslate`, while preserving physical key
  identity and the existing composed-text path. Logical values are cached per
  loop turn and revalidated when the input source changes; releases reuse their
  press value. `null` means no translation was attempted, while
  `Key.Unidentified` reports an unrepresentable result. Dead-key text
  composition remains owned by AppKit, and there is no public ABI change.
- The AppKit backend now supports gamepads on macOS 13 and later through the
  GameController framework (`Capability.GAMEPAD` and a non-null
  `ApplicationHost.gamepads()` follow that gate; pre-13 opens no native
  factory). A connected pad emits `GamepadConnected` followed by a complete
  initial button/axis snapshot (neutral values included, delivered as snapshot
  notifications rather than physical transitions; a fully mapped standard pad
  reports 17 buttons and 6 axes, visible in `gamepads()` during `onStart`).
  Standard controls map from the actual GameController element names — A/B/X/Y
  to SOUTH/EAST/WEST/NORTH, shoulders to bumpers, stick clicks to
  LEFT/RIGHT_STICK, triggers to both digital button and analog axis,
  Menu/Options/Home to START/SELECT/HOME, dpad to four digital buttons, and
  thumbsticks to four axes with Y positive up, clamped to the contract ranges —
  while unknown, ambiguous, changed-alias, kind-mismatched or non-finite inputs
  are ignored without changing the recognized counts. Portable `GamepadId`s are
  allocated by the backend and a reconnect gets a fresh id and snapshot.
  Native callbacks only append detached events to a lock-protected FIFO and
  wake the loop; delivery runs on the loop thread after pointer events with
  per-source FIFO, press/release pairs and duplicate suppression, and teardown
  closes observations then session before window teardown with no synthetic
  disconnect and no callback after `onExit`. Rumble is intentionally not
  implemented (`RequestError.Unsupported` while active, `RequestError.Invalid`
  after close, no haptics calls). No common ABI change; hardware validation is
  manual opt-in (`KADRE_APPKIT_GAMEPAD_HARDWARE=1`) and is not claimed from the
  fake-native tests.
- The AppKit backend now emits `WindowEvent.Text` for committed text. The managed
  content view adopts `NSTextInputClient` (all 11 required selectors) and funnels
  immediate native-string commits only from `insertText:` — NSString and
  NSAttributedString, copied immediately, ASCII/accents/emoji UTF-16 ranges — into
  exactly one `Text` event per call, never from raw `NSEvent` responder strings,
  plus at most one deferred newline `Text` per outermost interpretation chain after
  normal completion when Return is interpreted as only `insertNewline:` with no
  `insertText:` commit anywhere in that chain. Inner frames never emit the fallback;
  immediate commits propagate on every frame exit, while newline intent propagates
  only on normal completion, so nested callback orders and caught exceptions cannot
  emit a duplicate newline. Marked IME text is tracked per window without emitting; eligible
  non-Command keyDowns are interpreted exactly once after the physical Key,
  Command shortcuts including Cmd-Q skip interpretation, focus loss or close
  cancels the composition without a stale commit or replay, and late text callbacks
  after focus loss are rejected. Returned attributed strings and the empty
  marked-text attributes array are owned per view until close; unknown text
  geometry answers NSNotFound rather than a fabricated zero. Inline marked-text
  display, per-character candidate geometry and real input-source dead-key/IME
  validation remain out of scope (manual opt-in, not claimed from synthetic
  events).
- `kadre-win32` now emits `WindowEvent.Text` for committed text through a per-window TSF
  receiver. Key filtering runs before `TranslateMessage`; character messages are routed once,
  including UTF-16 surrogate pairs and `WM_UNICHAR`, and application writeback is applied only
  after the native callback returns. Composition preedit is tracked without being emitted;
  a normal committed replacement produces one `Text` event, while explicit cancellation adopts
  the provisional snapshot, terminates the composition and restores the base document without a
  stale commit. Focus loss and window close cancel the receiver before HWND destruction, and a
  store can be reused after focus returns. Return produces one newline through the TSF submit
  path. That text-input change initially left logical keys null; the active-layout mapping is
  described above. Real Japanese/Chinese IME, AZERTY/AltGr and dead-key hardware validation
  remains manual and is not claimed from the synthetic native scenarios.
- `kadre-win32` filters public `WindowEvent.Text` delivery for Ctrl, Alt and Win shortcuts
  without changing accepted TSF document writeback. Ordinary text and Return remain allowed;
  printable right-Alt AltGr input is retained, while ISO-control commits are rejected. Real
  modifier and IME hardware validation remains manual.
- `Monitor.bounds` (`LogicalBounds?`, default `null`) and the new
  `LogicalBounds(origin, size)` value expose a display's full bounds in the global,
  primary-relative, top-left logical point space that `WindowChrome.setPosition` consumes.
  The AppKit backend captures the complete `NSScreen.frame()` atomically — exact logical size
  from the frame, bottom-left origin converted with the main display height read once per
  sample — and refreshes `bounds` on the stable monitor handle; other backends keep the
  default `null` rather than a fabricated `(0, 0)` origin. Compatibility: the default getter
  preserves Kotlin source compatibility for recompiled implementors, but this is not a
  blanket binary-compatibility guarantee — precompiled and klib implementors must be
  recompiled and validated, and a generic `bounds` name can collide with an implementor
  member. Multi-monitor placement is validated with deterministic fake-source tests only
  (single-display development machine); a real two-display run remains a manual follow-up.
- Consumer documentation for the AppKit backend: the new
  `docs/docs/appkit-guide.md` guide (coordinates and snapshot repository, JVM
  startup flags, a compiled game + debug window example, secondary-thread
  requests, focus, pointer lock, fullscreen, frame pacing, delivery guarantees
  and current limits), linked from the README, the docs home page, the getting
  started page and the MkDocs navigation; README fixes (`:kadre-win32` added to
  the backend and module tables and to the publication list, `:kadre-wayland`
  marked as source-only, the `allTests` label scoped to the `:kadre` KMP targets
  with `:kadre-appkit:test` documented as the AppKit verification entry point);
  and AppKit-scoped KDoc delivery qualifiers on `Application.onSuspended`,
  `Application.onResumed`, `Application.onExit`, `WindowEvent.RedrawRequested`
  and `EventLoop.wakeUp`. Documentation and KDoc only: production behavior and
  the public ABI are unchanged.
- `Application.onSuspended` / `Application.onResumed` are now driven on AppKit.
  The backend observes the application hide, unhide and occlusion-state
  notifications and delivers suspend/resume on the main thread, in FIFO order,
  de-duplicating overlapping causes. The suspended state is `hidden || occluded`:
  the initial hidden state is sampled once after launch, occlusion is tracked from
  notifications, and no synthetic initial or exit `onResumed` is delivered.
  Closing the last window can suspend (a windowless application has no visible
  window part and reads as occluded), and mapping a visible window can resume.
  Intra-application focus changes alone do not suspend. Other backends are
  unchanged.
- `WindowAttributes.activateOnShow` lets an AppKit window be shown without being
  made key. The default `true` preserves the existing behavior; `false` shows the
  window with `orderFrontRegardless()` only, both at creation and through
  `WindowChrome.visible`, while a later native click can still focus an interactive
  window. Other backends currently ignore this AppKit-specific policy and keep
  their existing behavior.
- `org.graphiks.kadre.win32` adds an owner-thread `Win32Toolkit`, a
  hidden-control-window message pump using `MsgWaitForMultipleObjectsEx`, and
  `Poll`, `Wait`, `WaitUntil`, cross-thread wake/exit and owner-thread callback
  delivery. Owned windows expose `NativeSurface.Win32` with `Created`, `Resized`
  and `Lost`, logical/drawable geometry changes, scale changes, coalesced
  `CloseRequested` and idempotent close. Chrome applies title, visibility,
  position, size limits, resizing, decorations and stacking. The event loop
  scopes per-monitor v2 DPI awareness to its owner thread and restores the
  caller context. Manual borderless fullscreen uses the current monitor bounds,
  preserves the HWND and surface, certifies native readback and restores
  placement, frame styles, visibility and stacking. Chrome intents are deferred
  while borderless is active and applied on restoration; hidden and fixed-size
  windows are accepted. Display topology exposes stable monitor handles, the
  native primary monitor and device names, and read-only video modes with their
  current mode. Keyboard input exposes physical key identities, modifiers,
  repeat and focus-loss releases; logical keys use the active-layout mapping described above.
  Committed text is delivered through the Win32 TSF receiver described below. Pointer input covers movement, buttons, entry/leave, multi-button
  drag capture and line/pixel scrolling. Cursor icons use exact system resources
  and visibility uses an independent per-window transparent cursor. Pointer lock
  combines foreground Raw Input with owner-scoped cursor confinement, emits
  coalesced raw motion, updates confinement on geometry changes, and releases
  on unlock, focus loss, hide and close; foreign cursor clips and raw-input
  registrations are refused. Exclusive fullscreen is wired to KFFI's display-mode
  and window-presentation services as described in its own entry above; window chrome,
  positioning, decorations, display topology, keyboard, pointer, cursor icon, cursor
  position, pointer lock and exclusive fullscreen capabilities are advertised.
- `kadre-win32` implements `CursorControl.setPosition(PhysicalPosition)` and advertises
  `Capability.CURSOR_POSITION`. Positions use global physical virtual-screen coordinates;
  requests outside the current clip are invalid before a native write, and success requires
  exact position readback plus an unchanged clip so pointer-lock confinement remains intact.
  Injected tests cover accepted and rejected positioning under lock. The separate native
  opt-in `KADRE_WIN32_CURSOR_POSITION_NATIVE=1` runs a one-pixel move with initial-position
  restoration in `finally`; interactive pointer lock remains a different opt-in and is not
  required by this scenario. No public ABI change is introduced.
- `kadre-win32` adds the interactive `pointer-lock-cursor-reposition` scenario, gated by
  `KADRE_WIN32_INTEGRATION=1`, `KADRE_WIN32_POINTER_LOCK_INTERACTIVE=1` and
  `KADRE_WIN32_CURSOR_POSITION_NATIVE=1` because it moves the real cursor. Under an active
  pointer lock it certifies that in-clip `CursorControl.setPosition` warps read back exactly
  and keep the confinement clip and lock ownership, that an out-of-clip warp is refused as
  `Invalid` before any native write without moving the cursor, and that raw motion stays
  owned afterwards; unlock restores the desktop clip and the driver restores the initial
  foreground window, cursor position, cursor handle and clip. Every step prints a PROOF
  line. Routine runs and CI never execute the interactive scenarios. No public ABI change
  is introduced.
- Public windowing contract in `org.graphiks.kadre`: windows, native surfaces,
  input events, optional capabilities and typed request results, with no
  rendering API dependency.
- `org.graphiks.kadre.headless`: a backend with a manual clock, deterministic
  event injection and an explicit surface lifecycle, usable in CI and by
  consumers to test their own rendering and input code.
- Backend contract tests covering surface lifecycle, redraw coalescing, close
  semantics and typed failures.
- `kadre` Kotlin Multiplatform library foundation targeting JVM, Android, iOS
  arm64, and iOS Simulator arm64
- Contributor-facing MkDocs and Dokka documentation for the library foundation
- Support pages pointing to the `Graphiks-org/kadre` repository documentation,
  issues, and discussions
- Code of Conduct, CONTRIBUTING, SECURITY, SUPPORT, and CHANGELOG documents
- `org.graphiks.kadre.appkit`: the macOS windowing backend, built on AppKit
  through `kffi-objc`. It creates real `NSWindow`s, installs a `CAMetalLayer`
  and exposes it as `NativeSurface.MetalLayer`, and reports geometry changes as
  `SurfaceEvent.Resized`. Consumers must start the JVM with
  `-XstartOnFirstThread`, because AppKit gates window creation on the process
  main thread, and with `--enable-native-access=ALL-UNNAMED`, because the
  bindings go through `java.lang.foreign`.
- `kadre-appkit` exposes per-window cursor icons and visibility through AppKit
  cursor rects. Shapes without a public native equivalent and cursor positioning
  report `RequestError.Unsupported`.
- `kadre-appkit` reports read-only monitor video modes from CoreGraphics on
  macOS 26 and later. Sizes use physical pixels, refresh rates are rounded to
  millihertz, and `0` means unknown. Older systems and stale display reads
  return an empty mode list or a null current mode; changing display modes
  remains unsupported.
- `kadre-appkit` supports one process-wide pointer lock through a listen-only
  CoreGraphics event tap. Locking requires Input Monitoring permission, reports
  denial as a typed platform failure without prompting, and delivers summed
  unaccelerated pointer deltas as `DeviceEvent.RawPointerMotion`. Focus loss and
  window close release the lock; focus return does not relock automatically. Failures from native
  focus or tap callbacks are reported on the next event-loop turn, not thrown through AppKit.
  Raw motion is relative and unaccelerated: positive `dx` points right, positive `dy`
  points down, and a delivered value coalesces native events into sums since the previous drain
  rather than per-event or fixed-per-frame quantities. Units stay backend-native unaccelerated
  values, summed without scaling or sign inversion; no portable physical-pixel/point conversion
  or cross-backend magnitude equality is implied. The stream carries no `WindowId` because it
  belongs to the one process-wide lock owner. Cursor warping remains unsupported.
- `kadre-appkit` activates an unbundled JVM and delivers keyboard, pointer,
  scroll, focus and close-request input through a real `NSEvent` pump and a
  managed content view. The red window button and Cmd-Q emit `CloseRequested`
  without terminating the host, and `wakeUp` interrupts `Wait`/`WaitUntil` from
  a secondary thread. `WindowEvent.Key.logical` remains `null`; logical key mapping is separate
  from this commit-only text work. Inline marked-text display, per-character candidate geometry
  and real input-source dead-key/IME validation remain out of scope (manual opt-in).
- `kadre-appkit` completes real borderless fullscreen transitions in an
  unbundled JVM. Native scenarios verify the enter/exit notifications and the
  style mask, including a window that becomes resizable after its creation.
- `kadre-appkit` supports exclusive fullscreen on macOS 26 and later through
  creation attributes and `WindowChrome.setFullscreen`, reported as
  `Capability.EXCLUSIVE_FULLSCREEN`. A request resolves a public monitor and
  video mode to exactly one CoreGraphics display ID and native mode identity
  before any capture, refusing a foreign or stale monitor and rejecting a mode
  that is unavailable or ambiguous rather than choosing arbitrarily. Exclusive
  mode requires a visible window but accepts fixed-size windows, and a direct
  Borderless ↔ Exclusive switch is refused: call `setFullscreen(null)` first.
  Conflicting chrome writes are deferred during exclusive control and applied
  after restoration, the existing `CAMetalLayer` and surface address are
  preserved across the transition, and display mode, window style, frame and
  level are restored on exit; on close the restoration is best-effort, with
  every cleanup failure aggregated and thrown once cleanup has run. A partly
  failed entry or exit keeps the leases that still need restoration and
  retries them on the next request.
  Known limitation: automatic reconciliation after an external display is
  unplugged or reconfigured is out of scope; the next explicit request reads
  the native state back and reports `RequestError.Platform` on divergence
  instead of a false no-op success.
- `org.graphiks.kadre.wayland`: the Wayland windowing backend, built on
  `kffi-wayland`. It creates `xdg_toplevel` windows, publishes
  `NativeSurface.Wayland` from the compositor's first `configure` and honours
  all three `ControlFlow` modes with a single `poll(2)`. Consumers must pass
  `--enable-native-access=ALL-UNNAMED`, because the bindings go through
  `java.lang.foreign`.
- `kadre-wayland` negotiates xdg-decoration v1 server-side decorations at
  creation when `decorations = true`: it requests SSD mode, waits for the
  compositor's initial decoration mode before exposing the surface, and
  destroys each decoration proxy before its toplevel.
- `WindowAttributes.appId` lets each consumer choose the identity sent as
  Wayland's `app_id`. The empty default leaves it unset; the software demo opts
  into `org.graphiks.kadre.demo` instead of the backend imposing that identity
  on every window. During incubation this adds a constructor parameter and is
  binary-breaking for precompiled consumers; all ABI dumps are regenerated.
- `kadre-wayland` delivers input. `wl_seat` is bound when the compositor
  advertises one, and keyboard, pointer and focus events reach the window they
  name: `Focused`, `Key` with its modifiers and repeat flag, `PointerEntered`,
  `PointerMoved`, `PointerButton` and `Scroll`. A pointer frame is applied
  atomically, so a wheel notch reported both as a continuous delta and as a
  `value120` produces one event, in lines.
- Known limitation of that backend: a key has no logical identity and text is
  never produced. Interpreting a keymap needs `xkbcommon`, which the bindings
  do not expose, so `WindowEvent.Key.logical` is `null`. A virtual keyboard
  shows the difference plainly: it uploads its own keymap, so the codes it
  injects name the keys of that keymap and not the evdev ones. Auto-repeat is
  owned by the compositor and forwarded with `repeat = true`; the backend neither
  disables it nor synthesizes additional presses.
- Known limitation of that backend: `visible`, runtime changes to `decorations`, and `level` still store the requested value without enforcing it. Wayland decoration is a creation-time SSD request; `WINDOW_CHROME` remains unclaimed.
- Known limitation of that backend: size, min-size and max-size requests are
  asynchronous. The kffi setters have no error channel, so the compositor's
  answer arrives through a later `configure`, not through the creation result.
- Known limitation of that backend: surface scale remains fixed at `1`.
  Display hotplug is tracked for the lifetime of the connection; scaled outputs
  remain outside this first version's supported envelope.
- `Capability.KEYBOARD` and `Capability.POINTER` answer "does this toolkit
  deliver input at all". Both are reported from what the compositor or the
  platform announced rather than from the platform name: a headless Wayland
  session announces no capability until an input device exists. `kadre-appkit`
  claims both because its `NSEvent` pump delivers them.
- `kadre-evdev` carries the Linux `KEY_*` numbering of the physical key vocabulary
  (`Scancode.evdevCode()`, `Scancode.fromEvdev()`, `PhysicalKey.fromEvdev()`), moved out of the
  portable `:kadre` module so the common ABI carries no platform numbering. A platform code
  converts to a named key or to `PhysicalKey.Native` when this library does not name it.
  The Japanese `CONVERT`/`NON_CONVERT` entries are removed: they duplicated `HENKAN`/`MUHENKAN`,
  the same physical keys under their Windows names, and a shared code would have made the reverse
  lookup ambiguous. Eight entries report no code — the Brazilian ABNT keys, Windows virtual keys
  and vendor keys evdev does not define — instead of a fabricated number.
- `Monitor.id` carries an opaque `MonitorId` that is stable for the continuous
  presence of a display and changes when the display is unplugged and plugged
  back in. The default is `null`, so backends that do not track display identity
  compile unchanged. `MonitorSnapshot` is an immutable `Monitor` reading with a
  defensively copied mode list and value equality over every portable field.
  `DisplayEvent.Added`, `DisplayEvent.Removed` and `DisplayEvent.Changed` are
  delivered through `Application.onDeviceEvent` and carry these snapshots, with
  `Removed` holding the last known state; a refresh that changes no portable
  field delivers no `Changed`. `Capability.DISPLAY_HOTPLUG` is claimed only by
  backends that deliver these events, guarantee non-null identifiers and publish
  a fresh immutable topology from `displays()` after each event. The headless
  and Wayland backends claim it; the AppKit backend does not. Adding `Monitor.id`
  to the interface and the new public types regenerates all `kadre` ABI dumps;
  no AppKit source or dump changes.
- The Wayland backend tracks output hotplug for the lifetime of the connection: outputs
  are added, changed and removed at runtime and delivered as `DisplayEvent` values through
  `Application.onDeviceEvent`, `ApplicationHost.displays()` always returns the current
  immutable topology, and every monitor carries a stable `Monitor.id` (a replugged output
  receives a fresh identity). The backend now claims `Capability.DISPLAY_HOTPLUG`.

### Fixed
- `kadre-appkit` detects Command+Q from the logical `q`/`Q` produced by the
  active keyboard layout instead of the US physical keycode `0x0C`. Shortcut
  detection translates with Command alone, preserving CloseRequested with
  Shift, Option, Control and Caps Lock as well as the existing close fan-out;
  the delivered Key event keeps its real modifiers and logical value. Unknown
  or unrepresentable translations never fall back to a physical keycode. No
  public ABI changes.
- `kadre-appkit` preserves events beyond the 256-event pump limit. The pump
  previously dequeued one additional event before stopping, dropping it; it now
  leaves the next event queued for the following turn, preserving FIFO order.
- `kadre-appkit` records unexpected GameController physical-input observation
  failures for `close()` instead of converting every kffi `Result.failure` into
  no observation. Expected unavailable observations and controllers that disconnect
  during installation still produce snapshot-only connections, so a normal unplug
  race cannot fail loop teardown.
- `kadre-appkit` bounds `ControlFlow.Wait` and `WaitUntil` by the remaining time
  to the next exclusive-display recovery retry when leases are pending, so a due
  release no longer needs an external event to be retried. Earlier application
  deadlines and explicit wakes are preserved, and the remaining delay uses the
  registry's injected monotonic clock.
- `kadre-appkit` re-invalidates per-window cursor rectangles whenever a window becomes
  key, so icon/visibility state is not lost across a resign/regain cycle and the stale
  default arrow does not reappear; focus-invalidation failures are deferred to the loop
  thread rather than escaping the native delegate.
- `kadre-appkit` delivers exactly one `SurfaceEvent.Lost` per closed window, with
  `SurfaceHost.current == null` inside the callback and no input, redraw or close events
  after it; a second `close()` is a no-op. Final cleanup now closes the windows still open
  at exit and delivers their losses **before** `Application.onExit` — previously `onExit`
  ran first and observed open windows with a live surface — and events still queued
  at exit are delivered in FIFO order instead of being purged. No callback
  is dispatched after `runBlocking` returns.
- `kadre-appkit` refuses `WindowAttributes.surfaceRequirements.layerBacked = false` with
  `RequestError.Unsupported` before any native allocation: AppKit requires a layer-backed
  surface. Wrong-thread refusal keeps its precedence, and external-surface adoption is
  unchanged.
- `kadre-appkit` refuses nested or concurrent event loops before AppKit launch
  and releases the process-wide guard in `finally`, allowing sequential loops
  after normal or exceptional returns.
- `kadre-appkit` wakes blocked event loops for accepted programmatic `createWindow`,
  `requestRedraw` and `requestClose` calls. Off-thread redraw/close requests on open windows
  now throw `IllegalStateException` before queue mutation instead of being accepted.
- **Breaking ABI:** `WindowEvent.Key.logical` now accepts the intended
  `org.graphiks.kadre.Key` values (`Key.Character`, `Key.Named`, and others)
  instead of recursively referencing `WindowEvent.Key`. The constructor,
  component and getter signatures change accordingly; existing binaries are
  incompatible and must be recompiled against the corrected ABI.
- `kadre-appkit` serializes borderless fullscreen toggles and preserves the
  latest intent while the current native transition finishes. Contradictory
  requests are reconciled one at a time, and style writes wait until that
  intent reaches the native state instead of being written between transitions.
- `kadre-appkit` coalesces consecutive pointer move and drag samples instead
  of queueing every callback. Buttons, keys, focus and scroll deltas keep their
  order and are never dropped, including during nested native modal loops.
- `kadre-appkit` enforces main-thread confinement for owned window creation
  and every `WindowChrome` member. Request functions report `RequestError.Invalid`
  before native work; property access throws `IllegalStateException`.
- `kadre-appkit` creates title strings in a confined arena and drains the
  temporary `NSString` in an autorelease pool, both at creation and in the
  chrome setter, instead of leaking UTF-8 bytes in `Arena.global()`.
- `kadre-appkit` closes every window still owned by the host when
  `runBlocking` returns, including exceptional exits. Final window and surface
  callbacks are delivered before `onExit`, which runs exactly once after that
  cleanup; creation after exit reports `RequestError.Invalid`, and closed
  windows are purged from the host.
- `kadre-appkit` maps `LogicalPosition` in the global primary-display point
  space using `CGMainDisplayID`, instead of assuming the first `NSScreen` is
  the main display. Non-finite positions and degenerate display heights are
  refused, and `setPosition` now documents that it moves the outer frame.
- `kadre-appkit` samples the physical keycode for `flagsChanged` instead of
  toggling local modifier state. A modifier released after a focus change can
  no longer be reported as a new press, and focus loss releases the keys the
  consumer was holding.
- `kadre-appkit` refuses fullscreen requests on invisible windows and defers
  style/collection writes during fullscreen transitions. Rewriting the mask
  while fullscreen previously made AppKit abort because the fullscreen bit was
  cleared outside a transition; deferred changes are applied after exit.
- `kadre-appkit` no longer spins or relies on a bounded sleep for
  `ControlFlow.Wait`. Its `NSEvent` pump blocks until an event or deadline, and
  `EventLoop.wakeUp` posts an application-defined event and wakes the main
  CoreFoundation run loop from the calling thread.
- `kadre-appkit` no longer leaks autoreleased `NSArray`/`NSString` objects from
  the display topology and from the primary-screen lookup, which ran outside an
  autorelease pool on a process that never calls `-[NSApplication run]`.
- `kadre-appkit` propagates scale changes and explicitly synchronizes
  `CAMetalLayer.drawableSize` at creation and on every geometry change.
  Previously it relied on the `bounds x contentsScale` derivation, which left
  the initial drawable size wrong and preserved a stale size across resizes.
  The layer's `alloc` retain is also released on every installation exit.
- `chrome.title` reports the title a window was created with, and writing the
  same title twice no longer allocates a second `NSString`.
- Default snapshot publication version when no workflow version is provided.
- `kadre-appkit` keeps a borderless window resizable: `NSWindowStyleMaskBorderless`
  is zero, so a window created with `decorations = false, resizable = true` lost
  the resize bit, and turning decorations back on restored only the title bar.
- `kadre-appkit` emits `WindowEvent.ScaleFactorChanged` when only the scale
  factor changes, instead of reporting every geometry change as
  `WindowEvent.Resized`.
- `kadre-appkit` keeps `Monitor` handles stable for as long as the display stays
  connected: `monitors()` and `primary` rebuilt every handle on every call, so
  no consumer could key a map on a `Monitor`.
- `kadre-appkit` reports `RequestError.Invalid` for requests made on a closed
  window, and the surface handle drops to `null` once the `NSWindow` is
  released, instead of messaging a released object.
- `kadre-appkit` answers `WindowChrome.setFullscreen` from the intent it tracks
  instead of the style mask, which only gains `NSWindowStyleMaskFullScreen` when
  AppKit's animation ends: two calls in one frame used to toggle twice, or not at
  all, while both reported success. A window that cannot be resized, and a
  `FullscreenMode.Exclusive` request at creation, are now refused with
  `RequestError.Invalid` and `RequestError.Unsupported` instead of opening
  windowed.
- `kadre-appkit` keeps `NSWindowCollectionBehaviorFullScreenPrimary` in sync
  with the mutable `resizable` intent. A window created fixed-size and then made
  resizable previously answered `Success` while `toggleFullScreen:` did nothing.
- `kadre-appkit` notices a fullscreen transition it did not request. The tracked
  intent was never reconciled with the style mask, so after the system UI left
  fullscreen a later `setFullscreen(Borderless)` answered `Success` and did
  nothing. The intent is reconciled when the mask changes, which is also what
  keeps an animation in flight from being read as a refusal.
- `kadre-wayland` refuses requests on a closed window with `RequestError.Invalid`,
  ignores chrome writes after close, and drops the native surface handle before
  destroying its proxies. The native conformance driver reproduced a libwayland
  segmentation fault before these guards were added.
- `kadre-wayland` propagates an initial fullscreen refusal instead of returning
  a window that cannot honour its creation attributes. Size requests remain
  asynchronous for the reason documented above.
- `kadre-wayland` does not swallow `EventLoop.wakeUp`, `requestRedraw` or
  `requestClose` under `Wait`/`WaitUntil`. A wake-only poll now returns to the
  application, and window requests signal the same descriptor. Native watchdog
  tests blocked before this fix and pass without their fallback exit now.
- `kadre-wayland` treats EINTR as a retryable poll interruption and a compositor
  disconnect as terminal: live surfaces are invalidated, `SurfaceEvent.Lost` is
  delivered once, and `runBlocking` returns through `onExit` instead of spinning.
- `kadre-wayland` keeps every advertised `wl_output` instead of overwriting
  globals by interface name, binds each at `min(advertisedVersion, 4)`, and
  reports a failed output bind or roundtrip during `connect()` instead of
  returning partial topology silently.
- The Wayland software demo releases its buffers, drops its rendering references
  and exits on `CloseRequested`. It previously kept painting a destroyed surface
  and reproduced a SIGSEGV in `wl_proxy_marshal_flags`.
- The AppKit native `input-burst` scenario now feeds real factory `NSEvent`s
  directly to a test-owned, isolated `AppKitWindowInput` queue on the main
  thread instead of posting a burst into the shared `NSApplication` queue, so
  real mouse input and event-pump delivery turns can no longer interfere with
  its coalescing assertions. Test harness only; production behavior is
  unchanged.

- `kadre-appkit` routes a window-less scroll event to the owned window under its
  event-time screen point, falling back to the key window when no owned window
  is hit, instead of dropping the event or delivering it to the wrong window.
  Scroll positions are converted from screen to view coordinates through the
  target window, so `WindowEvent.Scroll.position` is correct for a hovered
  window that is not key.
- `kadre-appkit` input views answer `acceptsFirstMouse:` with `true`, so the
  click that activates a background window is also delivered to that window as
  `WindowEvent.PointerButton` instead of only moving focus. The AppKit native
  scenario suite gains a `multi-window` scenario covering per-window key, mouse
  and scroll routing, focus crossing, cursor icons, redraw coalescing and close
  isolation across two live windows.
- `kadre-appkit` disables AppKit window tabbing on every created window
  (`NSWindowTabbingModeDisallowed`, applied in `AppKitWindow.create` before the
  window is ordered front or shown), so game and debug windows stay independent
  even when the user's global `AppleWindowTabbingMode=always` preference would
  merge a newly shown window into an existing tab group with shared geometry and
  a single key window. The native `tabbing-policy` scenario pins the mode
  readback on two live windows, and the `multi-window` scenario asserts it too.
- The AppKit native `multi-window` scenario re-fronts its windows and retries
  activation before hit-testing because another application's window can cover
  the sample points until this app is active. Test harness only; production
  behavior is unchanged.
- `kadre-appkit` routes keyboard Cmd-Q through one internal host callback
  (`AppKitHost.requestCloseFromApplication`, the same fan-out the terminate
  delegate already used) instead of requesting close only on the key window,
  so every open window receives exactly one `CloseRequested` by construction.
  `performClose`/`windowShouldClose:` stays per-window, the key window still
  enqueues `Key(Q)` first, and a standalone input queue keeps its local close.
  The native `multi-window` scenario pins the terminate fan-out control, the
  Cmd-Q fan-out and the per-window `performClose` control across two live
  windows.
- The AppKit native `multi-window` scenario gains pointer-lock coexistence
  characterization (explicit permission-denied preflight, second-owner
  `Invalid`, focus-loss release within a deadline) and the suite gains a
  separate `multi-window-fullscreen` scenario covering borderless fullscreen
  enter/exit on one window while a second window's layer identity and Created
  count stay stable. Test harness only; pointer-lock and fullscreen production
  behavior is unchanged.
- `kadre-appkit` no longer drops a suspend-observer failure recorded after
  observer registration but before `onStart`: pre-start cleanup rethrows it
  failure-only through the existing cleanup accumulator, so the startup failure
  stays primary with the recorded failure suppressed, and no suspend/resume edge
  or application callback is delivered before start.
- `kadre-appkit` wakes a blocked event loop when an occlusion reader failure or
  a negative occlusion sentinel is recorded while the suspend controller is
  still open. The record decision is atomic under one lock, the wake runs
  outside all locks, close winning first means no record and no wake, an
  already-earned wake still fires when close races in afterward, and the
  original failure stays primary with any wake failure suppressed.
- The AppKit conformance driver now has a single entry point: the JUnit fork in
  `AppKitConformanceProcessTest` under `:kadre-appkit:test`, after removing the
  dead `appKitConformance` Gradle task. The fork gains hardened process cleanup
  (synchronized output, supervised drain, destroy/reap and an exact `RESULT ok`
  line), the driver resolves its window by exactly-one title match instead of
  array index, and `setPosition` readback is polled under a bounded ~2 s timeout
  against the strict <1.0-point predicate, with timeout never reported as
  success.
- The AppKit suspend/resume conformance harness now rejects `<record-error>`
  notification markers and asserts main-thread delivery for every notification
  and application suspend/resume callback record. The long-wait phase snapshots
  notifications immutably at first pump return, and the wrapper requires stable
  PASS labels for specific at-wake `NSApplicationDidHideNotification` plus exact
  `[SUSPENDED]` callback evidence, worded noncausally: the evidence co-occurs
  with the early return without claiming DidHide or a production wake caused it.
  Test harness only; production behavior is unchanged.

### Built with
- Kotlin 2.5.0, Gradle 9.6.1, AGP 9.0.0
