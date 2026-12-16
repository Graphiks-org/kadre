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
