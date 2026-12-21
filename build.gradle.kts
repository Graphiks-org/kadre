group = "org.graphiks"

// The fast lane: what has to hold on every branch, without the simulator and the native targets
// `check` pulls in. `:kadre-appkit:test` forks the AppKit conformance driver on the process main
// thread, which is the only way to exercise a backend that refuses to run off it. The Wayland
// backend's own conformance run (`:kadre-wayland:waylandConformance`) needs a compositor, so only
// its portable tests belong here.
tasks.register("jvmCheck") {
    group = "verification"
    description = "Runs the JVM-side verification: the portable tests and both desktop backends."
    dependsOn(":kadre:jvmTest", ":kadre-evdev:test", ":kadre-appkit:test", ":kadre-wayland:test")
}
