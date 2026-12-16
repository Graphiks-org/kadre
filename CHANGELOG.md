# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [Unreleased]

### Changed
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

### Added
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
  main thread.

### Fixed
- Default snapshot publication version when no workflow version is provided.

### Built with
- Kotlin 2.5.0, Gradle 9.6.1, AGP 9.0.0
