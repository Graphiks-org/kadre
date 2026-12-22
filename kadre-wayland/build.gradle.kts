plugins {
    // Shared JVM policy: toolchain 25, warnings as errors, explicit API, the ABI dump in api/, and
    // JUnit 5 for every test.
    id("ygdrasil.conventions.jvm-library")

    // The demo has to run inside a Linux container, because libwayland does not exist on the
    // development host. This module therefore ships a runnable distribution, where the AppKit
    // backend can fork a JavaExec in place.
    application
}

// JVM only on purpose: kffi-wayland is a JVM facade over libwayland-client through the Foreign
// Function and Memory API. A Kotlin/Native Wayland backend would be a different binding, not a
// different module.
dependencies {
    // `api`: the module's public surface hands out kadre windows and traverses back to them.
    api(project(":kadre"))
    // The evdev numbering lives in its own module so the portable core carries no Linux
    // vocabulary; `wl_keyboard` codes are translated through it. Internal: no evdev type crosses
    // this module's public surface.
    implementation(project(":kadre-evdev"))
    // `api` too, and for the same reason: `WaylandWindowBackend` is typed in kffi classes, so a
    // consumer of the escape hatch needs them on its own compile classpath. `kffi-posix` stays
    // internal — the wake descriptor never crosses the public surface.
    api(libs.kffi.wayland)
    implementation(libs.kffi.posix)

    testImplementation(kotlin("test"))
}

// kffi reaches libwayland through the Foreign Function and Memory API, so every test JVM needs the
// native access flag.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

application {
    mainClass.set("org.graphiks.kadre.wayland.demo.DemoMainKt")
}

tasks.named<JavaExec>("run") {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// The native contract driver needs a real compositor, so it stays out of `jvmCheck`. The Sync
// distribution lets the macOS host build the test runtime and copy it into the Linux preview
// container, where libwayland and sway actually exist.
val waylandConformanceClasspath = sourceSets["test"].runtimeClasspath

tasks.register<JavaExec>("waylandConformance") {
    group = "verification"
    description = "Drives the Wayland backend through the windowing contract on a real compositor."

    dependsOn(tasks.named("testClasses"))
    classpath = waylandConformanceClasspath
    mainClass.set("org.graphiks.kadre.wayland.WaylandConformanceDriverKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }

    onlyIf("WAYLAND_DISPLAY must name a running compositor") {
        System.getenv("WAYLAND_DISPLAY") != null
    }
}

tasks.register<Sync>("waylandConformanceDist") {
    group = "verification"
    description = "Builds a flat test runtime that can be copied into the Linux Wayland container."

    dependsOn(tasks.named("testClasses"))
    from(waylandConformanceClasspath)
    into(layout.buildDirectory.dir("wayland-conformance"))
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
}
