# kadre documentation

`kadre` is a Kotlin Multiplatform windowing contract for the Graphiks ecosystem.
It exposes native surface handles and input events without selecting Vulkan,
Metal, D3D12, WebGPU or a software renderer for the consumer.

## Current status

The project is incubating. The portable contract and deterministic headless
backend are complemented by real JVM backends for AppKit on macOS, Win32 on
Windows and Wayland on Linux. Each backend documents its supported envelope;
capabilities stay absent or conservatively unclaimed until they are enforced, and
request failures are typed.

## Supported targets

- JVM (Java 25)
- Android (minSdk 24)
- iOS arm64
- iOS Simulator arm64

## Local development commands

Use these commands from the repository root:

```bash
./gradlew :kadre:jvmTest
./gradlew :kadre-wayland:test
./gradlew build
./gradlew :docs:embedDokkaIntoMkDocs
```

## Wayland preview

`kadre-wayland` creates `xdg_toplevel` windows and publishes
`NativeSurface.Wayland` after the compositor's first configure. It supports
`Poll`, `Wait` and `WaitUntil`, seat input, multiple outputs and explicit surface
loss on disconnect. `WindowAttributes.appId` controls the Wayland `app_id`; its
empty default leaves the identity unset.

The first version keeps surface scale at 1 and does not enforce `visible`,
`decorations` or `level`. Display hotplug is tracked on Wayland: outputs are
added, changed and removed at runtime with stable monitor identities. The
portable contract defines `DisplayEvent` topology change notifications with
stable `MonitorId` identity and immutable `MonitorSnapshot` readings, delivered
through `Application.onDeviceEvent`. The headless and Wayland backends deliver
these events and claim `Capability.DISPLAY_HOTPLUG` with non-null monitor
identities.
 Logical key identity and
text need xkbcommon bindings that are not exposed yet. See the CHANGELOG for the
complete limits and the README for the visible Docker/VNC preview and native
liveness scenarios. An explicit `activateOnShow = false` reports `Unsupported`
at creation, before any native resource is created: Wayland leaves activation
to the compositor.

## Creation attributes on AppKit, Win32 and Wayland

None of the AppKit, Win32 and Wayland backends silently ignores
`WindowAttributes.appId` or `WindowAttributes.activateOnShow`. Wayland applies a
non-empty `appId` as the toplevel `app_id` and refuses an explicit
`activateOnShow = false`; AppKit honors `activateOnShow = false` (the window is
shown without being made key) and refuses a non-empty `appId`; Win32 refuses
both a non-empty `appId` and an explicit `activateOnShow = false`. Every refusal
is a `RequestError.Unsupported` reported at creation, before any native resource
is created. The defaults — empty `appId`, `activateOnShow = true` — are accepted
everywhere. The deterministic headless backend accepts every attribute and is
outside this decision.

## AppKit consumer guide

Building a macOS application on `kadre-appkit`? The
[AppKit consumer guide](appkit-guide.md) covers the coordinate and the snapshot
repository, the two required JVM startup flags, a compiled game + debug window
example, and the backend's delivery guarantees and current limits. Contributors
verify the backend with `./gradlew :kadre-appkit:test`.

## Win32 consumer guide

Building a Windows application on `kadre-win32`? The
[Win32 consumer guide](win32-guide.md) covers publication and JVM startup, the
exact capability matrix, a compiled two-window example, per-`WindowId` redraw and
surface routing, suspend/resume behavior, and the limits that still require
manual hardware validation. Contributors run `./gradlew :kadre-win32:test` and
set `KADRE_WIN32_INTEGRATION=1` for the owned-HWND process scenarios.

## API reference

The API reference is generated with Dokka and embedded into this MkDocs site.
After running `./gradlew :docs:embedDokkaIntoMkDocs`, browse the generated API
pages locally or through the published site at
<https://graphiks-org.github.io/kadre/>.

## Project links

- Repository: <https://github.com/Graphiks-org/kadre>
- Documentation site: <https://graphiks-org.github.io/kadre/>
- Contributing guide: [CONTRIBUTING.md](https://github.com/Graphiks-org/kadre/blob/master/CONTRIBUTING.md)
- Support: [SUPPORT.md](https://github.com/Graphiks-org/kadre/blob/master/SUPPORT.md)
