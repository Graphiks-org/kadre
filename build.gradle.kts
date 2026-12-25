group = "org.graphiks"

// kadre tracks kffi's snapshot line: kffi publishes 1.0.0-SNAPSHOT on every merge to master, and a
// kadre release needs a released kffi first. Gradle caches changing modules for 24 h by default,
// which would serve a stale kffi for a day after a merge. Re-validate changing modules at every
// build instead, so the co-development loop is "merge kffi, rebuild kadre", with no
// --refresh-dependencies and no composite build pointing at a local checkout.
allprojects {
    configurations.all {
        resolutionStrategy.cacheChangingModulesFor(0, "seconds")
    }
}

// The fast lane: what has to hold on every branch, without the simulator and the native targets
// `check` pulls in. `:kadre-appkit:test` forks the AppKit conformance driver on the process main
// thread, which is the only way to exercise a backend that refuses to run off it. The Wayland
// backend's own conformance run (`:kadre-wayland:waylandConformance`) needs a compositor, so only
// its portable tests belong here.
tasks.register("jvmCheck") {
    group = "verification"
    description = "Runs the JVM-side verification: the portable tests and all desktop backends."
    dependsOn(":kadre:jvmTest", ":kadre-evdev:test", ":kadre-appkit:test", ":kadre-wayland:test", ":kadre-win32:test")
}
