# kadre - Kotlin Multiplatform library foundation (JVM / Android / iOS)

[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-purple?logo=kotlin)](https://kotlinlang.org)
[![Gradle](https://img.shields.io/badge/Gradle-9.6.1-blue?logo=gradle)](https://gradle.org)
[![AGP](https://img.shields.io/badge/AGP-9.0.0-green?logo=android)](https://developer.android.com/build/releases/gradle-plugin)
[![JDK](https://img.shields.io/badge/JDK-25-red?logo=openjdk)](https://openjdk.org)
[![CI](https://github.com/Graphiks-org/kadre/actions/workflows/ci.yml/badge.svg)](https://github.com/Graphiks-org/kadre/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=plastic)](LICENSE)
[![Contributing](https://img.shields.io/badge/Contributing-guide-purple)](CONTRIBUTING.md)
[![Project: Incubating](https://img.shields.io/badge/Status-Incubating-orange)](https://github.com/Graphiks-org/kadre)

<!-- ==========================================
     BADGES DE STATUT DE PROJET PERSONNALISABLES
     Décommentez un seul badge lorsque le statut du projet évolue.
     ========================================== -->

<!-- STATUT : EN PLANIFICATION (PLANNING) -->
<!-- [![Project: Planning](https://img.shields.io/badge/Status-Planning-blue)](https://github.com/Graphiks-org/kadre) -->

<!-- STATUT : INCUBATION / EN DÉVELOPPEMENT (INCUBATING) -->
<!-- [![Project: Incubating](https://img.shields.io/badge/Status-Incubating-orange)](https://github.com/Graphiks-org/kadre) -->

<!-- STATUT : STABLE / PRÊT PRODUCTION (STABLE) -->
<!-- [![Project: Stable](https://img.shields.io/badge/Status-Stable-green)](https://github.com/Graphiks-org/kadre) -->

<!-- STATUT : DÉPRÉCIÉ (DEPRECATED) -->
<!-- [![Project: Deprecated](https://img.shields.io/badge/Status-Deprecated-red)](https://github.com/Graphiks-org/kadre) -->

<!-- STATUT : ARCHIVÉ (ARCHIVED) -->
<!-- [![Project: Archived](https://img.shields.io/badge/Status-Archived-lightgrey)](https://github.com/Graphiks-org/kadre) -->

`kadre` is a Kotlin Multiplatform windowing contract for the Graphiks
ecosystem. It exposes windows, native surface handles, input events and typed
request results without choosing a rendering API. The repository also provides
a deterministic headless backend and real AppKit, Win32 and Wayland backends.

This is an **incubating library**: the portable contract and each backend's
supported envelope are still evolving. Backend limits are documented in the
CHANGELOG and KDoc, and capabilities stay unclaimed until the backend enforces them.

- [Supported targets](#supported-targets)
- [Consuming kadre](#consuming-kadre)
- [Current library contract](#current-library-contract)
- [Versioning and publication](#versioning-and-publication)
- [Contributing](#contributing)
- [Project architecture](#project-architecture)
- [CI/CD workflow](#cicd-workflow)
- [Useful development commands](#useful-development-commands)
- [License](#license)

## Supported targets

| Target | Configuration | Notes |
|--------|---------------|-------|
| **JVM** | Kotlin/JVM | JDK 25 toolchain |
| **Android** | Kotlin Multiplatform Android library | `minSdk 24`, `compileSdk 37` |
| **iOS** | `iosArm64()` | Physical iOS devices |
| **iOS Simulator** | `iosSimulatorArm64()` | Apple Silicon simulators |

The supported target set is intentionally limited to the current foundation.
Additional Kotlin/Native targets can be introduced when the library contract
requires them.

| Backend | Runtime | Purpose |
|---------|---------|---------|
| `kadre` headless | Every core target | Deterministic contract and consumer tests |
| `kadre-appkit` | JVM on macOS | Real `NSWindow` and `CAMetalLayer` surfaces |
| `kadre-win32` | JVM on Windows | Real `HWND` windows; chrome, positioning and decorations |
| `kadre-wayland` | JVM on Linux | Real `xdg_toplevel` and `wl_surface` handles; source only, not published |
| `kadre-evdev` | JVM on Linux | Linux `KEY_*` numbering of the key vocabulary, shared by the Linux backends |

## Consuming kadre

Publication is configured for Maven Central under the `org.graphiks` group.
The root Kotlin Multiplatform coordinate is:

```kotlin
implementation("org.graphiks:kadre:1.0.0-SNAPSHOT")
```

For a Kotlin Multiplatform consumer, declare the dependency in `commonMain`:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("org.graphiks:kadre:1.0.0-SNAPSHOT")
        }
    }
}
```

The default development version is `1.0.0-SNAPSHOT`. Replace it with an
explicit release version when consuming a published release. Platform
variants are resolved by Gradle from the Kotlin Multiplatform metadata.

The dependency gives access to the portable contract. Platform backends are
separate modules, so a consumer only pulls the window system it actually uses.

### Consuming the AppKit backend

On macOS, add the AppKit backend next to the core coordinate:

```kotlin
implementation("org.graphiks:kadre-appkit:1.0.0-SNAPSHOT")
```

The snapshot line also resolves the kffi runtime dependencies
(`org.graphiks.kffi:objc` and `org.graphiks.kffi:posix` in `1.0.0-SNAPSHOT`)
from the Sonatype snapshots repository, so declare it next to `mavenCentral()`:

```kotlin
repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}
```

Start the JVM on the process main thread with `-XstartOnFirstThread` (AppKit
gates window creation on the main thread) and
`--enable-native-access=ALL-UNNAMED` (the kffi bindings use the FFM API), and
call `EventLoop.runBlocking` on that same thread; at most one AppKit event
loop may be active per process. See the
[AppKit consumer guide](docs/docs/appkit-guide.md) for the complete compiled
example, the delivery guarantees and the current limits.

### Consuming the Win32 backend

On Windows with JDK 25, add the Win32 backend next to the core coordinate:

```kotlin
implementation("org.graphiks:kadre-win32:1.0.0-SNAPSHOT")
```

Declare the Sonatype snapshots repository shown above while the transitive
`org.graphiks.kffi:win32` runtime resolves from the snapshot line. Start the JVM
with `--enable-native-access=ALL-UNNAMED`, then create and run the event loop on
the same thread; `EventLoopConfig.anyThread=true` is unsupported. See the
[Win32 consumer guide](docs/docs/win32-guide.md) for the capability matrix, the
compiled multi-window example, redraw/wake guarantees, suspend/resume semantics
and the manual hardware validation limits.

## Current library contract

The portable `org.graphiks.kadre` package contains:

- `Toolkit` and `DesktopToolkit` for backend capabilities and event loops;
- `Application` and `ApplicationHost` for the consumer-owned lifecycle;
- `Window`, `WindowAttributes` and optional chrome, pointer-lock and cursor capabilities;
- `NativeSurface` handles for Vulkan, Metal, D3D12, WebGPU or software rendering;
- keyboard, pointer, touch, scroll and surface-lifecycle events;
- `RequestResult` failures instead of silent no-ops;
- `DisplayTopology` and `Monitor` for display enumeration, with `MonitorId`
  stable identity, immutable `MonitorSnapshot` readings and `DisplayEvent`
  topology change notifications delivered through `Application.onDeviceEvent`.

`org.graphiks.kadre.headless` provides a manual clock and deterministic event
injection for consumer tests. `kadre-appkit` and `kadre-wayland` are JVM
backends; the latter creates real `xdg_toplevel` surfaces through `kffi-wayland`.
`kadre-evdev` carries the Linux evdev `KEY_*` numbering of the key vocabulary,
kept out of the portable core so its ABI stays platform-free.
`kadre-win32` delivers committed text through a per-window TSF receiver, with
deferred writeback and composition cancellation on focus loss or close. Preedit
is not emitted as committed text. Logical keys come from the active-layout
`ToUnicodeEx` translation copied by KFFI before `TranslateMessage`; physical
identity stays layout-independent and releases reuse their press value.
Modifier/toggle transitions and unmatched releases expose `null`, while dead
keys expose `Key.Dead` without driving composition. The current KFFI snapshot
does not provide a standalone dead-key accent. Real IME, AZERTY/AltGr and
dead-key hardware validation remains manual.
`kadre-win32` publishes immutable `MonitorSnapshot` topologies and delivers
`DisplayEvent.Added`, `Changed` and `Removed` through
`Capability.DISPLAY_HOTPLUG`. Initial monitors are visible during `onStart`.
Canonical QDC `monitorDevicePath` values joined to GDI device names correlate
presence; `HMONITOR`, friendly names and enumeration order never allocate an ID.
An owned hidden HWND copies arrival/removal payloads, consecutive notifications
are coalesced into one loop-thread sample, and the final topology is published
before application callbacks. Retired presences receive a fresh process-local
ID on reappearance, even when the canonical path and portable values are
unchanged. A coherent zero inventory publishes an empty topology. Clone,
duplicate, missing or ambiguous mappings fail closed and retain the last good
topology; close emits no synthetic removal. Unobserved ABA transitions between
native calls cannot be excluded, and physical unplug/replug is not claimed as
hardware-certified. Mixed-DPI logical bounds remain `null`.
`kadre-win32` also exposes standard XInput gamepads through `GamepadSource` and
`Capability.GAMEPAD`. Initial pads are visible during `onStart`; `Connected` is
followed by the recognized button/axis snapshot in stable enum order, and native
callbacks wake `Wait` and `WaitUntil` through a locked FIFO. A fully mapped pad
reports 16 buttons and 6 axes, with no invented `HOME` button or persistent name.
Trigger buttons use the XInput threshold 30; stick deadzones are 7849 and 8689.
Observed reconnections receive fresh portable IDs. Non-standard subtypes are
ignored, rumble is unsupported, and a replacement between two native polls can
remain invisible. Physical connection, reconnection and rumble are not claimed
as hardware-validated.
The library exposes native handles and capabilities, not a rendering API.

## Versioning and publication

`kadre` follows Semantic Versioning once its public contract is established.
During foundation work, the default version remains `1.0.0-SNAPSHOT`.

Gradle version selection uses the `releaseVersion` property:

```bash
./gradlew build -PreleaseVersion=1.0.0-SNAPSHOT
```

The release workflow publishes every configured module to Maven Central from
`master`, release tags, or an explicit workflow dispatch version. Publication
coordinates are:

| Context | Coordinate |
|---------|------------|
| Kotlin Multiplatform root | `org.graphiks:kadre` |
| JVM variant | `org.graphiks:kadre-jvm` |
| Android variant | `org.graphiks:kadre-android` |
| iOS variants | Generated Kotlin Multiplatform target artifacts |
| AppKit backend | `org.graphiks:kadre-appkit` |
| Win32 backend | `org.graphiks:kadre-win32` |
| Linux evdev vocabulary | `org.graphiks:kadre-evdev` |

## Contributing

Contributions are welcome. Please see:

- [Contributing Guide](CONTRIBUTING.md)
- [Code of Conduct](CODE_OF_CONDUCT.md)
- [Security Policy](SECURITY.md)
- [Support](SUPPORT.md)
- [Changelog](CHANGELOG.md)

Before opening a pull request, run the local JVM test task and the full build.
Pull requests targeting `master` also run the deep multiplatform CI checks.

## Project architecture

This repository is a standalone Kotlin Multiplatform build with five library
modules and one documentation module:

| Module | Purpose |
|--------|---------|
| `:kadre` | The portable windowing contract and its headless backend |
| `:kadre-appkit` | The macOS AppKit backend, published as `org.graphiks:kadre-appkit` |
| `:kadre-win32` | The JVM Win32 backend, published as `org.graphiks:kadre-win32` |
| `:kadre-evdev` | The Linux evdev keycode vocabulary, published as `org.graphiks:kadre-evdev` |
| `:kadre-wayland` | The JVM Wayland backend, with native conformance tests against a real compositor; source only, not published |
| `:docs` | Dokka API output, MkDocs content, and contributor documentation |
| `buildSrc` | Internal Kotlin and publication conventions |

The project deliberately does not copy the native FFI, cinterop, JNI, or
benchmark modules from `kffi`. The relationship to `kffi` is structural:
`kadre` uses the same kind of standalone KMP library, publication, Dokka, and
CI foundations while leaving its own runtime scope open.

## Documentation

API documentation is generated with Dokka and embedded into the MkDocs site.
Generate it locally with:

```bash
./gradlew :docs:embedDokkaIntoMkDocs
```

The documentation site is published at
<https://graphiks-org.github.io/kadre/>. The source repository is
<https://github.com/Graphiks-org/kadre>.

## CI/CD workflow

The GitHub Actions workflows provide separate checks for library builds,
documentation, policy validation, and publication:

- **Fast-track checks** run `./gradlew jvmCheck` on branches and pull requests
  that do not target `master`: the portable JVM tests, AppKit conformance on
  macOS, Win32 portable tests, and Wayland's portable tests.
- **Deep checks** run `./gradlew check` for pushes to `master` and pull requests
  targeting `master`, covering JVM, Android and iOS Simulator paths plus the
  published ABI.
- **Windows native checks** run `:kadre-win32:check` and `:kadre:jvmTest` on
  `windows-latest` with JDK 25 and `KADRE_WIN32_INTEGRATION=1`. The interactive
  pointer-lock scenario remains a separate explicit opt-in.
- **Documentation deployment** generates Dokka output, embeds it into MkDocs,
  builds the Material site, and deploys it to GitHub Pages.
- **Publication** runs `publishToMavenCentral`, which covers every published
  module (`:kadre`, `:kadre-appkit`, `:kadre-evdev` and `:kadre-win32`), with the configured
  Maven Central and signing credentials. The snapshot line resolves `kffi` from the Sonatype
  snapshots repository; a release line needs a released `kffi` first.
- **PR policy** validates the branch prefix, Conventional Commit title and
  subjects, required PR headings, changelog decision, documentation decision,
  and linear history.

## Useful development commands

### Inspect the project model

```bash
./gradlew projects
```

### Run the JVM-side verification

```bash
./gradlew jvmCheck
```

### Run the Win32 checks and consumer conformance

On Windows, enable the owned-HWND scenarios and run the complete checks:

```bash
export KADRE_WIN32_INTEGRATION=1
unset KADRE_WIN32_POINTER_LOCK_INTERACTIVE
./gradlew :kadre-win32:check :kadre:jvmTest
```

The check includes the forked `Win32ConformanceProcessTest` watchdog scenarios.
To run one public consumer scenario directly, select `poll-redraw`,
`wait-redraw` or `waituntil-redraw`:

```bash
./gradlew :kadre-win32:win32Conformance -Pwin32ConformanceScenario=poll-redraw
```

### Run the native Wayland conformance driver

This task needs a running compositor named by `WAYLAND_DISPLAY`; it is deliberately
not part of `jvmCheck`. `:kadre-wayland:waylandConformanceDist` builds the same
test runtime as a flat directory that can be copied into the Linux preview container.

```bash
./gradlew :kadre-wayland:waylandConformance
```

On a macOS host, the Docker preview supplies a visible sway session mirrored over
VNC at `vnc://localhost:5900`. The image is a development preview, not a hermetic
CI image; its base tag and distribution packages are intentionally not digest-pinned.

```bash
docker build -t kadre-wayland-preview docker/wayland-preview
docker run -d --name kadre-wayland -p 5900:5900 kadre-wayland-preview
./gradlew :kadre-wayland:waylandConformanceDist
docker exec kadre-wayland rm -rf /opt/kadre-conformance
docker cp kadre-wayland/build/wayland-conformance kadre-wayland:/opt/kadre-conformance
docker exec -e XDG_RUNTIME_DIR=/tmp/xdg-runtime \
  -e WAYLAND_DISPLAY="$(docker exec kadre-wayland cat /tmp/kadre-wayland-display)" \
  kadre-wayland /opt/java/openjdk/bin/java --enable-native-access=ALL-UNNAMED \
  -cp '/opt/kadre-conformance:/opt/kadre-conformance/*' \
  org.graphiks.kadre.wayland.WaylandConformanceDriverKt
```

Reconnect to the visible demo on 5900 with TigerVNC:

```bash
/Applications/TigerVNC.app/Contents/MacOS/vncviewer -SecurityTypes=None -Shared=1 127.0.0.1::5900
```

`WaylandLivenessDriverKt` takes one scenario name: `topology [count]`, `wake`,
`redraw`, `close` or `appid [identity]`. Its watchdogs fail instead of hanging when
a wake or request is swallowed. `disconnect` expects the compositor to be terminated
externally after `READY disconnect` and verifies `SurfaceEvent.Lost` plus `onExit`;
it needs that external termination, so it is not run in the shared preview suite.
The `appid` scenario also needs `SWAYSOCK` in the Java process environment so it can
read the real sway tree.

`WaylandDecorationDriverKt` checks server-side decorations against a separate test
container, `kadre-wayland-decoration-test`, published on host port **5901** so the
visible demo on 5900 stays untouched. The container needs `jq` (the IPC assertions
parse `swaymsg -t get_tree` through it) alongside `swaymsg` and `grim`. Its three
scenarios are:

- `ssd <before.png> <after.png>`: with `decorations = true`, sway must show a
  native title bar, and a drag on that title bar must move the window by exactly
  (100, 50). The real client content size — tracked from the `SurfaceEvent.Created`
  and `SurfaceEvent.Resized` sizes the backend delivers, with a buffer attached for
  each delivered size — must be exactly 800×480 before and after the drag, in
  addition to the IPC `geometry` checks. The drag is injected through a virtual
  pointer on a **separate** client connection, with motion extents of **1280×720**
  (the headless output size) and a start point at the absolute centre of the node's
  `deco_rect`.
- `opt-out`: the same mapping recipe with `decorations = false` must keep no title
  bar and the real content at 800×480.
- `creation-failure`: a child probe refuses an exclusive-fullscreen creation and
  the parent reads its `WAYLAND_DEBUG=1` log to prove every proxy is destroyed,
  decoration first, in wire order.

The preview sway config deliberately imposes no outer-frame `resize set` rule on the
demo window: the content size comes from `WindowAttributes.size`, and the outer frame
may be larger because it includes the SSD title bar and borders. Such a rule would
size the frame including that chrome and shrink the real content through a reducing
`xdg_toplevel.configure`, which the real-size assertions above exist to catch.

Copy the runtime into the test container, then invoke each scenario through the
preview helper, which sets `XDG_RUNTIME_DIR`, `WAYLAND_DISPLAY` and the
conformance classpath:

```bash
./gradlew :kadre-wayland:waylandConformanceDist
docker exec kadre-wayland-decoration-test rm -rf /opt/kadre-conformance
docker cp kadre-wayland/build/wayland-conformance kadre-wayland-decoration-test:/opt/kadre-conformance
docker/wayland-preview/run-test-main.sh kadre-wayland-decoration-test \
  org.graphiks.kadre.wayland.WaylandDecorationDriverKt ssd /tmp/ssd-before.png /tmp/ssd-after.png
docker/wayland-preview/run-test-main.sh kadre-wayland-decoration-test \
  org.graphiks.kadre.wayland.WaylandDecorationDriverKt opt-out
docker/wayland-preview/run-test-main.sh kadre-wayland-decoration-test \
  org.graphiks.kadre.wayland.WaylandDecorationDriverKt creation-failure
```

`WaylandResizeDriverKt` runs the permanent resize scenario against the same
`kadre-wayland-decoration-test` container (port **5901**), also deliberately
not part of `jvmCheck`. Its single scenario is `resize <after.png>`: one
floating demo window with `decorations = false` must deliver an initial
`SurfaceEvent.Created` at exactly **800×480** real content, then receives two
sway commands, `[app_id="org.graphiks.kadre.demo"] resize set 640 400` then
`[app_id="org.graphiks.kadre.demo"] resize set 720 440`, and must deliver
**two distinct nonzero command-driven `SurfaceEvent.Resized` sizes**. The size
oracle is only what the backend delivers through `SurfaceEvent.Created` and
`SurfaceEvent.Resized`, plus the exact dimensions of the buffer attached for
each delivered event: every event, including duplicates, gets a freshly
allocated buffer whose width/height must equal the event size exactly, and the
replacement is attached and flushed before the previous buffer is retired with
`WaylandShmBuffer.retire()`. Sway command dimensions are **not** assumed to
equal client content dimensions — they can describe the outer frame — and IPC
`geometry` is **not** the oracle; IPC reads serve only as the mapping-readiness
gate. One bounded `grim` capture is written to `<after.png>`, then a **100 ms**
post-capture observation window follows during which any late size change fails
the run. The process prints `RESULT ok` and exits 0 on success, or
`RESULT <n> failure(s)` and exits 1 otherwise. Build, copy and run it through
the same preview helper:

```bash
./gradlew :kadre-wayland:waylandConformanceDist
docker exec kadre-wayland-decoration-test rm -rf /opt/kadre-conformance
docker cp kadre-wayland/build/wayland-conformance kadre-wayland-decoration-test:/opt/kadre-conformance
docker/wayland-preview/run-test-main.sh kadre-wayland-decoration-test \
  org.graphiks.kadre.wayland.WaylandResizeDriverKt resize /tmp/resize-after.png
```

For the demo input smoke, noble's `wtype 0.4` package emits a minimal keymap and
maps every attempted `a` form to code 1. Use the deterministic Escape stimulus and
let the initial delay establish focus first:

```bash
wtype -s 500 -P Escape -s 200 -p Escape
```

The expected demo lines are `ESCAPE PRESSED` and `ESCAPE RELEASED`; the evdev mapping
itself is pinned by the portable tests, not by this old input tool.

### Run JVM tests

```bash
./gradlew :kadre:jvmTest
```

### Run all target tests (`:kadre` only)

```bash
./gradlew allTests
```

`allTests` is defined by the Kotlin Multiplatform plugin on `:kadre` only: it
runs that module's targets and skips the JVM modules. To verify every module,
run `./gradlew jvmCheck` (fast lane) or `./gradlew check` (full, including the
ABI validation). The AppKit backend's verification entry point is
`./gradlew :kadre-appkit:test`, which forks the conformance driver and the
native scenarios on the process main thread.

### Build all modules

```bash
./gradlew build
```

### Generate and embed API documentation

```bash
./gradlew :docs:embedDokkaIntoMkDocs
```

### Inspect effective project identity

```bash
./gradlew :kadre:properties --no-daemon --console=plain -PreleaseVersion=
```

## License

MIT — see [LICENSE](LICENSE).
