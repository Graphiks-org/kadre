group = "org.graphiks"

// The fast lane: what has to hold on every branch, without the simulator and the native targets
// `check` pulls in. `:kadre-appkit:test` forks the AppKit conformance driver on the process main
// thread, which is the only way to exercise a backend that refuses to run off it.
tasks.register("jvmCheck") {
    group = "verification"
    description = "Runs the JVM-side verification: the portable tests and the AppKit backend."
    dependsOn(":kadre:jvmTest", ":kadre-appkit:test")
}
