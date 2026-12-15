plugins {
    // No version: the Kotlin Gradle plugin is already on buildSrc's classpath, and asking for a
    // version here makes Gradle refuse the request as unresolvable.
    id("org.jetbrains.kotlin.jvm")
    application
}

// JVM only on purpose: kffi-wayland is a JVM facade over libwayland-client through the Foreign
// Function and Memory API. A Kotlin/Native Wayland backend would be a different binding, not a
// different module.
kotlin {
    jvmToolchain(25)

    compilerOptions {
        allWarningsAsErrors.set(true)
    }

    explicitApi()
}

dependencies {
    implementation(project(":kadre"))
    implementation("org.graphiks.kffi:kffi-wayland")
    implementation("org.graphiks.kffi:kffi-posix")

    testImplementation(kotlin("test"))
}

// Same runner as the rest of the repository. `kotlin("test")` follows this choice and resolves to
// its JUnit 5 flavour, so no pinned jupiter dependency is needed here.
tasks.test {
    useJUnitPlatform()
}

application {
    mainClass.set("org.graphiks.kadre.wayland.demo.DemoMainKt")
}

// The demo is run inside the preview container, never on the development host: libwayland only
// exists there. `installDist` produces a self-contained directory that is mounted as is.
tasks.named<JavaExec>("run") {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
