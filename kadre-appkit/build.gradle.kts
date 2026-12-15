@file:OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)

plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(25)

    // Same policy as the portable module: a warnings-producing library fails its own build, and a
    // public signature cannot be widened silently.
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
    explicitApi()

    abiValidation {
    }
}

dependencies {
    api(project(":kadre"))
    implementation(libs.kffi.objc)
    testImplementation(kotlin("test"))
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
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
