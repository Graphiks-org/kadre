plugins {
    id("ygdrasil.conventions.jvm-library")
    // The same convention `:kadre` uses: only its KAR block is multiplatform-specific, so a plain
    // JVM module publishes through it too, rather than through a second POM definition.
    id("ygdrasil.conventions.kmp-publish")
}

dependencies {
    api(project(":kadre"))
    implementation(libs.kffi.objc)
    implementation(libs.kffi.posix)
    testImplementation(kotlin("test"))
}

// The convention carries the repository-wide description; this module is the one that is not the
// contract, so it says what it is. `:kadre` keeps the metadata it published before.
mavenPublishing {
    pom {
        description.set("AppKit windowing backend for kadre")
    }
}

// Foreign Function and Memory is how kffi reaches the Objective-C runtime, so every test JVM needs
// the native access flag.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// AppKit refuses NSWindow creation off `pthread_main_np()`. A Gradle Test worker runs tests on a
// pooled thread, so the AppKit conformance run is a forked application instead: this is how a
// consumer actually starts kadre on macOS.
tasks.register<JavaExec>("appKitConformance") {
    group = "verification"
    description = "Drives the AppKit backend through the windowing contract on the process main thread."

    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.graphiks.kadre.appkit.AppKitConformanceDriverKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    jvmArgs("-XstartOnFirstThread")
    outputs.upToDateWhen { false }

    onlyIf("the AppKit backend is macOS-only") {
        System.getProperty("os.name").startsWith("Mac OS")
    }
}
